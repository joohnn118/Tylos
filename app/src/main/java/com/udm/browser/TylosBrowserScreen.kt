package com.udm.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import androidx.core.content.ContextCompat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.ContextLocale
import com.udm.common.LatinText
import com.udm.common.LocaleNumbers
import com.udm.common.SpeedFormat
import com.udm.common.TechnicalClipboard
import com.udm.data.BrowserTabEntity
import com.udm.data.DownloadEntity
import com.udm.network.CapabilityProber
import com.udm.network.OriginScope
import com.udm.storage.SmartAutoRenamer
import com.udm.torrent.MagnetUriParser
import com.udm.ui.AddDownloadDialog
import com.udm.ui.BulkAddDialog
import com.udm.ui.PrivateBrowserActivity
import com.udm.ui.TylosViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TylosBrowserScreen(
    tylosViewModel: TylosViewModel,
    onNavigateToDownloads: () -> Unit = {},
    onOpenMagnet: (String) -> Unit = {},
    bottomNavClearance: Dp = 0.dp,
    onImmersiveModeChange: (Boolean) -> Unit = {},
    browserViewModel: BrowserViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val popupOpenedMsg = stringResource(R.string.browser_popup_opened_tab)
    val popupBlockedMsg = stringResource(R.string.browser_popup_blocked)
    val emptyClipboardMsg = stringResource(R.string.browser_clipboard_empty)
    val linkCopiedMsg = stringResource(R.string.media_grabber_link_copied)
    val bgTabOpenedMsg = stringResource(R.string.browser_opened_bg_tab)
    val cleanLinkCopiedMsg = stringResource(R.string.browser_clean_link_copied)
    val harvesterNoneMsg = stringResource(R.string.browser_harvester_none_found)
    val readerEmptyMsg = stringResource(R.string.browser_reader_mode_empty)
    val clipboardUrlLabel = stringResource(R.string.clipboard_label_url)
    val isDarkUi = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val pendingUrl by tylosViewModel.pendingBrowserUrl.collectAsState()
    val refreshTargetId by tylosViewModel.refreshTargetDownloadId.collectAsState()
    val hasActiveDownloads by remember(tylosViewModel) {
        tylosViewModel.activeDownloads
            .map { it.isNotEmpty() }
            .distinctUntilChanged()
    }.collectAsState(initial = false)
    val appSettings by browserViewModel.settings.collectAsState()
    val favicons by browserViewModel.favicons.collectAsState()
    val thumbnailVersion by browserViewModel.thumbnailVersion.collectAsState()
    val bookmarks by browserViewModel.bookmarks.collectAsState()
    val totalBlockedTrackers by browserViewModel.totalBlockedTrackers.collectAsState()
    val browserBanner by browserViewModel.statusMessage.collectAsState()

    val grabbedMediaByTab by browserViewModel.grabbedMediaByTab.collectAsState()
    val isProbingMedia by browserViewModel.isProbingMedia.collectAsState()

    LaunchedEffect(browserBanner) {
        val msg = browserBanner ?: return@LaunchedEffect
        tylosViewModel.showBanner(msg)
        browserViewModel.clearStatusMessage()
    }

    val searchEngine = remember(appSettings.defaultSearchEngine) {
        BrowserSearchEngine.fromId(appSettings.defaultSearchEngine)
    }
    val barPosition = remember(appSettings.browserBarPosition) {
        BrowserBarPosition.fromId(appSettings.browserBarPosition)
    }
    val adBlockLevel = remember(appSettings.browserAdBlockLevel) {
        AdBlockLevel.fromId(appSettings.browserAdBlockLevel)
    }
    val tabs = remember { mutableStateListOf<BrowserTabUiState>() }
    var activeTabKey by remember { mutableStateOf("") }
    val webViews = remember { mutableMapOf<String, WebView>() }
    val webViewLruOrder = remember { mutableListOf<String>() }
    val tabPageHosts = remember { ConcurrentHashMap<String, String>() }
    val tabPageUrls = remember { ConcurrentHashMap<String, String>() }
    val cachedTabBlobs = remember { mutableMapOf<String, ByteArray>() }
    val dirtyTabKeys = remember { mutableSetOf<String>() }
    var lastPersistedActiveKey by remember { mutableStateOf("") }
    var pendingSyncJob by remember { mutableStateOf<Job?>(null) }
    var standbyWebView by remember { mutableStateOf<WebView?>(null) }
    var urlInput by remember { mutableStateOf("") }
    var isEditingAddress by remember { mutableStateOf(false) }
    var findState by remember { mutableStateOf(FindInPageState()) }
    var showTabSwitcher by remember { mutableStateOf(false) }
    var showShieldSheet by remember { mutableStateOf(false) }
    var showBookmarksSheet by remember { mutableStateOf(false) }
    var showCustomizeSheet by remember { mutableStateOf(false) }
    var showBrowserSettingsSheet by remember { mutableStateOf(false) }
    var showMediaGrabberSheet by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showAddSpeedDialDialog by remember { mutableStateOf(false) }
    var editingSpeedDialItem by remember { mutableStateOf<SpeedDialItem?>(null) }
    var lastClosedTabUndo by remember { mutableStateOf<ClosedTabUndoRecord?>(null) }
    var intercepted by remember { mutableStateOf<InterceptedDownload?>(null) }
    var longPressTarget by remember { mutableStateOf<WebLongPressTarget?>(null) }
    var harvestedLinks by remember { mutableStateOf<List<HarvestedPageLink>?>(null) }
    var harvestedBulkText by remember { mutableStateOf<String?>(null) }
    var harvestedSessionSnapshot by remember { mutableStateOf<BrowserSessionSnapshot?>(null) }
    var tabBadgePulseKey by remember { mutableIntStateOf(0) }
    var customFullscreenView by remember { mutableStateOf<View?>(null) }
    var customFullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    val latestSettings by rememberUpdatedState(appSettings)
    val latestRefreshTargetId by rememberUpdatedState(refreshTargetId)
    val latestIsDarkUi by rememberUpdatedState(isDarkUi)
    var blockedRedirect by remember { mutableStateOf<BlockedRedirectNotice?>(null) }
    val allowedRedirectUrls = remember { ConcurrentHashMap<String, Long>() }
    val allowedRedirectHosts = remember { ConcurrentHashMap<String, Long>() }
    val tabLoadedFlags = remember { ConcurrentHashMap<String, Boolean>() }
    val tabLastUserTapAt = remember { ConcurrentHashMap<String, Long>() }
    val tabUserInitiatedNavInFlight = remember { ConcurrentHashMap<String, Boolean>() }
    val tabDesktopViewportInjected = remember { ConcurrentHashMap<String, Boolean>() }
    val screenOffPausedKeys = remember { mutableSetOf<String>() }
    var timersPausedForScreenOff by remember { mutableStateOf(false) }
    var tabsInitialized by remember { mutableStateOf(false) }
    val maxHidePx = with(density) { 104.dp.toPx() }
    val scrollDeltaAccum = remember { FloatArray(1) }
    var rawBarHidePx by remember { mutableFloatStateOf(0f) }
    var showScrollToTopChip by remember { mutableStateOf(false) }
    var activeTabProgress by remember { mutableIntStateOf(100) }
    var isZenMode by remember { mutableStateOf(false) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var overlayClipboardUrl by remember { mutableStateOf<String?>(null) }
    val pendingBlockedByTab = remember { ConcurrentHashMap<String, AtomicInteger>() }
    val blockedFlushScheduled = remember { AtomicBoolean(false) }
    val browserMainHandler = remember { Handler(Looper.getMainLooper()) }
    val activeTab = tabs.firstOrNull { it.key == activeTabKey } ?: tabs.firstOrNull()
    val activeTabMedia = activeTab?.let { grabbedMediaByTab[it.key] }.orEmpty()
    val isCurrentBookmarked = remember(bookmarks, activeTab?.url) {
        val current = activeTab?.url.orEmpty()
        current.isNotBlank() && current != TYLOS_HOME_URL && bookmarks.any { it.url == current }
    }
    val activeHost = activeTab?.displayHost.orEmpty()
    val isCurrentSiteAllowlisted = remember(appSettings.browserShieldAllowlist, activeHost) {
        activeHost.isNotBlank() && browserViewModel.adBlockEngine.isSiteAllowlisted(activeHost)
    }

    val effectiveBarHideTarget = if (
        activeTab?.isStartPage != false ||
        isEditingAddress ||
        findState.isVisible ||
        refreshTargetId != null
    ) {
        0f
    } else {
        rawBarHidePx.coerceIn(0f, maxHidePx)
    }
    val animatedBarHidePxState = animateFloatAsState(
        targetValue = effectiveBarHideTarget,
        animationSpec = tween(durationMillis = 180),
        label = "capsule_hide_px"
    )
    val animatedBottomNavClearance by animateDpAsState(
        targetValue = bottomNavClearance,
        animationSpec = tween(durationMillis = 180),
        label = "browser_nav_clearance"
    )

    var isImmersiveNavHidden by remember { mutableStateOf(false) }
    LaunchedEffect(activeTab?.isStartPage, activeTab?.key) {
        if (activeTab?.isStartPage != false) {
            isZenMode = false
        }
        val notice = blockedRedirect
        if (notice != null && (activeTab == null || activeTab.isStartPage || notice.tabKey != activeTab.key)) {
            blockedRedirect = null
        }
    }
    LaunchedEffect(blockedRedirect) {
        val currentNotice = blockedRedirect ?: return@LaunchedEffect
        delay(7_000L)
        if (blockedRedirect?.atMs == currentNotice.atMs) {
            blockedRedirect = null
        }
    }
    LaunchedEffect(
        activeTab?.isStartPage,
        isEditingAddress,
        isZenMode,
        findState.isVisible,
        refreshTargetId,
        showTabSwitcher,
        showMediaGrabberSheet,
        customFullscreenView
    ) {
        isImmersiveNavHidden = when {
            customFullscreenView != null -> true
            isEditingAddress -> true
            activeTab?.isStartPage != false ||
                    findState.isVisible ||
                    refreshTargetId != null ||
                    showTabSwitcher ||
                    showMediaGrabberSheet -> false
            isZenMode -> true
            else -> false
        }
    }
    DisposableEffect(customFullscreenView) {
        val window = context.findActivity()?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            if (customFullscreenView != null) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (customFullscreenView != null && window != null) {
                WindowCompat.getInsetsController(window, window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    LaunchedEffect(isImmersiveNavHidden) {
        onImmersiveModeChange(isImmersiveNavHidden)
    }
    DisposableEffect(Unit) {
        onDispose { onImmersiveModeChange(false) }
    }
    fun addressBarValueFor(tab: BrowserTabUiState): String =
        if (tab.isStartPage) "" else tab.url
    fun openFocusSearch() {
        urlInput = activeTab?.let { addressBarValueFor(it) }.orEmpty()
        overlayClipboardUrl = tylosViewModel.readClipboardUrlForSearchOverlay()
        browserViewModel.preResolveSearchEngineHost(searchEngine)
        isEditingAddress = true
    }
    fun flushTabsToDb(forceAll: Boolean = false) {
        if (!tabsInitialized) return
        pendingSyncJob?.cancel()
        pendingSyncJob = null

        val liveKeys = tabs.mapTo(HashSet()) { it.key }
        cachedTabBlobs.keys.retainAll(liveKeys)
        if (lastPersistedActiveKey.isNotBlank() && lastPersistedActiveKey != activeTabKey) {
            dirtyTabKeys.add(lastPersistedActiveKey)
        }
        if (activeTabKey.isNotBlank()) {
            dirtyTabKeys.add(activeTabKey)
        }

        val now = System.currentTimeMillis()
        val entities = tabs.mapIndexed { index, tab ->
            val needsPack = forceAll ||
                    tab.key in dirtyTabKeys ||
                    tab.key !in cachedTabBlobs
            val blob = if (needsPack) {
                packTabState(
                    tab = tab,
                    isActive = tab.key == activeTabKey,
                    webView = webViews[tab.key]
                ).also { cachedTabBlobs[tab.key] = it }
            } else {
                cachedTabBlobs[tab.key]!!
            }
            BrowserTabEntity(
                id = tab.dbId,
                position = index,
                url = tab.url,
                title = if (tab.isStartPage) "Tylos Home" else tab.title.ifBlank { tab.url },
                stateBlob = blob,
                updatedAt = now
            )
        }
        dirtyTabKeys.clear()
        lastPersistedActiveKey = activeTabKey
        browserViewModel.persistBrowserTabs(entities)
    }

    fun syncTabsToDb(dirtyKey: String? = activeTabKey, immediate: Boolean = false) {
        if (!tabsInitialized) return
        if (!dirtyKey.isNullOrBlank()) {
            dirtyTabKeys.add(dirtyKey)
        }
        if (immediate) {
            flushTabsToDb()
            return
        }
        pendingSyncJob?.cancel()
        pendingSyncJob = scope.launch {
            delay(1_100L)
            flushTabsToDb()
        }
    }
    fun updateTab(tabKey: String, transform: (BrowserTabUiState) -> BrowserTabUiState) {
        val idx = tabs.indexOfFirst { it.key == tabKey }
        if (idx >= 0) {
            tabs[idx] = transform(tabs[idx])
        }
    }

    fun closeFindInPage() {
        activeTab?.let { webViews[it.key]?.clearMatches() }
        findState = FindInPageState()
    }
    fun touchWebViewLru(tabKey: String) {
        webViewLruOrder.remove(tabKey)
        webViewLruOrder.add(tabKey)
    }

    fun pruneLiveWebViews(maxLive: Int = 6) {
        webViewLruOrder.retainAll(webViews.keys)
        webViews.keys.forEach { k ->
            if (k !in webViewLruOrder) webViewLruOrder.add(0, k)
        }
        if (webViews.size <= maxLive) return
        val mediaTabKey = browserViewModel.mediaController.mediaState.value?.tabKey
        while (webViews.size > maxLive) {
            val evictKey = webViewLruOrder.firstOrNull {
                it != activeTabKey && it != mediaTabKey
            } ?: break
            webViewLruOrder.remove(evictKey)
            val wv = webViews.remove(evictKey) ?: continue
            val tab = tabs.firstOrNull { it.key == evictKey }
            if (tab != null && !tab.isStartPage) {
                browserViewModel.captureTabThumbnail(evictKey, wv)
                val savedBundle = runCatching { Bundle().also { wv.saveState(it) } }.getOrNull()
                updateTab(evictKey) {
                    it.copy(
                        savedWebViewBundle = savedBundle,
                        isLoading = false,
                        progress = 100
                    )
                }
                dirtyTabKeys.add(evictKey)
            }
            runCatching {
                wv.stopLoading()
                wv.onPause()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            }
        }
    }

    fun selectTab(tabKey: String) {
        val currentKey = activeTabKey
        if (currentKey.isNotBlank() && currentKey != tabKey) {
            browserViewModel.captureTabThumbnail(currentKey, webViews[currentKey])
        }
        val target = tabs.firstOrNull { it.key == tabKey } ?: return
        closeFindInPage()
        activeTabKey = target.key
        urlInput = addressBarValueFor(target)
        isEditingAddress = false
        rawBarHidePx = 0f
        showScrollToTopChip = (webViews[target.key]?.scrollY ?: 0) > 450
        activeTabProgress = if (target.isStartPage || !target.isLoading) 100 else 35
        if (webViews.containsKey(target.key)) {
            touchWebViewLru(target.key)
            pruneLiveWebViews()
        }
        syncTabsToDb()
    }
    fun switchTabRelative(step: Int) {
        if (tabs.size <= 1) return
        val currentIdx = tabs.indexOfFirst { it.key == activeTabKey }.coerceAtLeast(0)
        val nextIdx = (currentIdx + step).coerceIn(0, tabs.lastIndex)
        if (nextIdx != currentIdx) {
            selectTab(tabs[nextIdx].key)
        }
    }

    fun openNewTab(initialUrl: String = TYLOS_HOME_URL) {
        if (activeTabKey.isNotBlank()) {
            browserViewModel.captureTabThumbnail(activeTabKey, webViews[activeTabKey])
        }
        closeFindInPage()
        val newTab = BrowserTabUiState(
            url = initialUrl,
            isDesktop = appSettings.browserDesktopDefault
        )
        tabs.add(newTab)
        activeTabKey = newTab.key
        urlInput = addressBarValueFor(newTab)
        isEditingAddress = false
        rawBarHidePx = 0f
        if (!newTab.isStartPage) {
            tabPageUrls[newTab.key] = initialUrl
            tabPageHosts[newTab.key] = normalizeHost(initialUrl)
            tabLoadedFlags[newTab.key] = false
            tabLastUserTapAt[newTab.key] = SystemClock.elapsedRealtime()
            tabUserInitiatedNavInFlight[newTab.key] = true
        }
        syncTabsToDb()
    }
    fun openBackgroundTab(initialUrl: String) {
        val trimmed = initialUrl.trim()
        if (trimmed.isBlank()) return
        if (MagnetUriParser.isMagnetUri(trimmed)) {
            onOpenMagnet(trimmed)
            return
        }
        val bgTab = BrowserTabUiState(
            url = trimmed,
            title = normalizeHost(trimmed).ifBlank { trimmed },
            isDesktop = appSettings.browserDesktopDefault
        )
        tabs.add(bgTab)
        tabPageUrls[bgTab.key] = trimmed
        tabPageHosts[bgTab.key] = normalizeHost(trimmed)
        tabBadgePulseKey++
        tylosViewModel.showBanner(bgTabOpenedMsg)
        syncTabsToDb()
    }

    fun exitHtmlFullscreen() {
        val cb = customFullscreenCallback
        customFullscreenView = null
        customFullscreenCallback = null
        runCatching { cb?.onCustomViewHidden() }
    }
    fun closeTab(tabKey: String) {
        val idx = tabs.indexOfFirst { it.key == tabKey }
        if (idx < 0) return
        val closingTab = tabs[idx]
        val wv = webViews.remove(tabKey)
        val savedBundle = if (!closingTab.isStartPage && wv != null) {
            Bundle().also { wv.saveState(it) }
        } else {
            closingTab.savedWebViewBundle
        }
        lastClosedTabUndo = ClosedTabUndoRecord(
            tab = closingTab.copy(savedWebViewBundle = savedBundle),
            index = idx
        )
        wv?.apply {
            stopLoading()
            removeAllViews()
            destroy()
        }
        tabPageHosts.remove(tabKey)
        tabPageUrls.remove(tabKey)
        tabLoadedFlags.remove(tabKey)
        tabLastUserTapAt.remove(tabKey)
        tabUserInitiatedNavInFlight.remove(tabKey)
        tabDesktopViewportInjected.remove(tabKey)
        cachedTabBlobs.remove(tabKey)
        dirtyTabKeys.remove(tabKey)
        pendingBlockedByTab.remove(tabKey)
        webViewLruOrder.remove(tabKey)
        browserViewModel.mediaController.onTabClosed(tabKey)
        browserViewModel.clearMediaForTab(tabKey)
        tabs.removeAt(idx)
        if (tabs.isEmpty()) {
            val fresh = BrowserTabUiState(
                url = TYLOS_HOME_URL,
                isDesktop = appSettings.browserDesktopDefault
            )
            tabs.add(fresh)
            activeTabKey = fresh.key
            urlInput = ""
        } else if (activeTabKey == tabKey) {
            val nextIdx = (idx - 1).coerceIn(0, tabs.lastIndex)
            activeTabKey = tabs[nextIdx].key
            urlInput = addressBarValueFor(tabs[nextIdx])
        }
        rawBarHidePx = 0f
        syncTabsToDb(immediate = true)
    }
    fun undoCloseTab() {
        val record = lastClosedTabUndo ?: return
        lastClosedTabUndo = null
        val restored = record.tab.copy(key = UUID.randomUUID().toString())
        val insertAt = record.index.coerceIn(0, tabs.size)
        tabs.add(insertAt, restored)
        activeTabKey = restored.key
        urlInput = addressBarValueFor(restored)
        if (!restored.isStartPage) {
            tabPageUrls[restored.key] = restored.url
            tabPageHosts[restored.key] = normalizeHost(restored.url)
        }
        rawBarHidePx = 0f
        syncTabsToDb()
    }

    fun closeOtherTabs() {
        val keep = activeTab ?: return
        val keysToRemove = tabs.filter { it.key != keep.key }.map { it.key }
        keysToRemove.forEach { key ->
            webViews.remove(key)?.apply {
                stopLoading()
                removeAllViews()
                destroy()
            }
            tabPageHosts.remove(key)
            tabPageUrls.remove(key)
            tabLoadedFlags.remove(key)
            tabLastUserTapAt.remove(key)
            tabUserInitiatedNavInFlight.remove(key)
            tabDesktopViewportInjected.remove(key)
            cachedTabBlobs.remove(key)
            dirtyTabKeys.remove(key)
            webViewLruOrder.remove(key)
            browserViewModel.mediaController.onTabClosed(key)
            browserViewModel.removeTabThumbnail(key)
            browserViewModel.clearMediaForTab(key)
        }
        tabs.removeAll { it.key != keep.key }
        lastClosedTabUndo = null
        syncTabsToDb(immediate = true)
    }

    fun closeAllTabs() {
        closeFindInPage()
        lastClosedTabUndo = null
        webViews.values.forEach { wv ->
            runCatching {
                wv.stopLoading()
                wv.removeAllViews()
                wv.destroy()
            }
        }
        webViews.clear()
        webViewLruOrder.clear()
        tabPageHosts.clear()
        tabPageUrls.clear()
        tabLoadedFlags.clear()
        tabLastUserTapAt.clear()
        tabUserInitiatedNavInFlight.clear()
        tabDesktopViewportInjected.clear()
        cachedTabBlobs.clear()
        dirtyTabKeys.clear()
        browserViewModel.mediaController.stopAndClear(sendJsStop = false)
        browserViewModel.clearAllThumbnails()
        browserViewModel.mediaGrabber.clearAll()
        tabs.clear()
        val fresh = BrowserTabUiState(
            url = TYLOS_HOME_URL,
            isDesktop = appSettings.browserDesktopDefault
        )
        tabs.add(fresh)
        activeTabKey = fresh.key
        urlInput = ""
        rawBarHidePx = 0f
        syncTabsToDb(immediate = true)
    }
    fun navigateTo(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return
        if (MagnetUriParser.isMagnetUri(trimmed)) {
            isEditingAddress = false
            focusManager.clearFocus()
            onOpenMagnet(trimmed)
            return
        }
        closeFindInPage()
        isEditingAddress = false
        focusManager.clearFocus()
        rawBarHidePx = 0f
        if (trimmed.equals(TYLOS_HOME_URL, ignoreCase = true)) {
            val current = activeTab ?: return
            webViews.remove(current.key)?.apply {
                stopLoading()
                removeAllViews()
                destroy()
            }
            tabPageHosts.remove(current.key)
            tabPageUrls.remove(current.key)
            tabLoadedFlags.remove(current.key)
            tabLastUserTapAt.remove(current.key)
            tabUserInitiatedNavInFlight.remove(current.key)
            tabDesktopViewportInjected.remove(current.key)
            webViewLruOrder.remove(current.key)
            browserViewModel.mediaController.onTabClosed(current.key)
            browserViewModel.removeTabThumbnail(current.key)
            browserViewModel.clearMediaForTab(current.key)
            updateTab(current.key) {
                it.copy(
                    url = TYLOS_HOME_URL,
                    title = "",
                    canGoBack = false,
                    canGoForward = false,
                    isLoading = false,
                    progress = 100,
                    blockedCount = 0,
                    redirectOriginUrl = null,
                    savedWebViewBundle = null,
                    isReaderMode = false
                )
            }
            urlInput = ""
            showScrollToTopChip = false
            activeTabProgress = 100
            pendingBlockedByTab.remove(current.key)
            syncTabsToDb()
            return
        }
        val formatted = when {
            trimmed.startsWith("http://", true) ->
                if (appSettings.browserForceHttps) "https://${trimmed.substring(7)}" else trimmed
            trimmed.startsWith("https://", true) -> trimmed
            trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
            else -> "${searchEngine.searchPrefix}${Uri.encode(trimmed)}"
        }
        urlInput = formatted
        val current = activeTab
        if (current != null) {
            tabPageUrls[current.key] = formatted
            tabPageHosts[current.key] = normalizeHost(formatted)
            tabLoadedFlags[current.key] = false
            tabLastUserTapAt[current.key] = SystemClock.elapsedRealtime()
            tabUserInitiatedNavInFlight[current.key] = true
            browserViewModel.clearMediaForTab(current.key)
            updateTab(current.key) {
                it.copy(
                    url = formatted,
                    blockedCount = 0,
                    redirectOriginUrl = null,
                    savedWebViewBundle = null
                )
            }
            webViews[current.key]?.loadUrl(formatted)
            syncTabsToDb()
        } else {
            openNewTab(formatted)
        }
    }

    // Initial tab restoration from Room BrowserDao
    LaunchedEffect(Unit) {
        val persisted = browserViewModel.loadPersistedTabs()
        tabs.clear()
        if (persisted.isNotEmpty()) {
            var restoredActiveKey: String? = null
            persisted.forEach { saved ->
                val unpacked = unpackTabState(saved.stateBlob)
                val normalizedUrl = if (
                    saved.url.isBlank() ||
                    saved.url == "https://duckduckgo.com" ||
                    saved.url == "https://duckduckgo.com/"
                ) {
                    TYLOS_HOME_URL
                } else {
                    saved.url
                }
                val uiTab = BrowserTabUiState(
                    key = if (saved.id != 0L) "tab_${saved.id}" else UUID.randomUUID().toString(),
                    dbId = saved.id,
                    title = if (normalizedUrl == TYLOS_HOME_URL) "" else saved.title.orEmpty(),
                    url = normalizedUrl,
                    isDesktop = unpacked.isDesktop,
                    savedWebViewBundle = if (normalizedUrl == TYLOS_HOME_URL) null else unpacked.webViewBundle
                )
                tabs.add(uiTab)
                if (!uiTab.isStartPage) {
                    tabPageUrls[uiTab.key] = normalizedUrl
                    tabPageHosts[uiTab.key] = normalizeHost(normalizedUrl)
                }
                if (unpacked.isActive && restoredActiveKey == null) {
                    restoredActiveKey = uiTab.key
                }
            }
            val chosen = tabs.firstOrNull { it.key == restoredActiveKey } ?: tabs.first()
            activeTabKey = chosen.key
            urlInput = addressBarValueFor(chosen)
        } else {
            val initial = BrowserTabUiState(
                url = TYLOS_HOME_URL,
                isDesktop = appSettings.browserDesktopDefault
            )
            tabs.add(initial)
            activeTabKey = initial.key
            urlInput = ""
        }
        tabsInitialized = true
    }
    LaunchedEffect(tabsInitialized) {
        if (!tabsInitialized) return@LaunchedEffect
        if (webViews.isEmpty() && standbyWebView == null && tabs.all { it.isStartPage }) {
            delay(280L)
            if (webViews.isEmpty() && standbyWebView == null) {
                runCatching {
                    standbyWebView = WebView(context).apply {
                        setBackgroundColor(
                            if (isDarkUi || appSettings.browserForceDarkWeb) android.graphics.Color.parseColor("#0B111A")
                            else android.graphics.Color.WHITE
                        )
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)
                        settings.javaScriptEnabled = appSettings.browserJavaScriptEnabled
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                    }
                }
            }
        }
    }
    LaunchedEffect(
        appSettings.browserForceDarkWeb,
        isDarkUi,
        appSettings.browserJavaScriptEnabled,
        appSettings.browserTextZoomPercent,
        appSettings.browserMediaNotificationEnabled,
        activeTab?.key,
        activeTab?.renderGeneration
    ) {
        webViews.values.forEach { wv ->
            applyWebDarkMode(wv, enabled = appSettings.browserForceDarkWeb, isAppDark = isDarkUi)
            if (wv.settings.javaScriptEnabled != appSettings.browserJavaScriptEnabled) {
                wv.settings.javaScriptEnabled = appSettings.browserJavaScriptEnabled
            }
            if (wv.settings.textZoom != appSettings.browserTextZoomPercent) {
                wv.settings.textZoom = appSettings.browserTextZoomPercent
            }
            if (appSettings.browserMediaNotificationEnabled) {
                browserViewModel.mediaController.installObserverIfEnabled(wv)
            }
        }
    }
    fun resumeIdleWebViewsAfterScreenOn() {
        if (timersPausedForScreenOff) {
            timersPausedForScreenOff = false
            (webViews.values.firstOrNull() ?: standbyWebView)?.let { wv ->
                runCatching { wv.resumeTimers() }
            }
        }
        if (screenOffPausedKeys.isNotEmpty()) {
            val pausedKeys = screenOffPausedKeys.toList()
            screenOffPausedKeys.clear()
            pausedKeys.forEach { key ->
                webViews[key]?.let { wv -> runCatching { wv.onResume() } }
            }
        }
        standbyWebView?.let { wv -> runCatching { wv.onResume() } }
    }

    DisposableEffect(lifecycleOwner, context) {
        val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        val mediaCtrl = browserViewModel.mediaController
                        val isMediaSessionPlaying = mediaCtrl.isMediaSessionActiveOrPlaying()
                        val isAudioOutputActive = runCatching {
                            (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isMusicActive == true
                        }.getOrDefault(false)

                        if (isMediaSessionPlaying || isAudioOutputActive) {
                            // Never pause global WebView timers or the playing tab while audio/media is active.
                            val playingTabKey = mediaCtrl.activeMediaTabKey()
                            if (playingTabKey != null) {
                                webViews.forEach { (k, wv) ->
                                    if (k != playingTabKey && screenOffPausedKeys.add(k)) {
                                        runCatching { wv.onPause() }
                                    }
                                }
                                standbyWebView?.let { runCatching { it.onPause() } }
                            }
                        } else {
                            webViews.forEach { (k, wv) ->
                                if (screenOffPausedKeys.add(k)) {
                                    runCatching { wv.onPause() }
                                }
                            }
                            standbyWebView?.let { runCatching { it.onPause() } }
                            val timerAnchor = webViews.values.firstOrNull() ?: standbyWebView
                            if (timerAnchor != null) {
                                runCatching { timerAnchor.pauseTimers() }
                                timersPausedForScreenOff = true
                            }
                        }
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        resumeIdleWebViewsAfterScreenOn()
                    }
                }
            }
        }
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                screenReceiver,
                screenFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumeIdleWebViewsAfterScreenOn()
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    if (activeTabKey.isNotBlank()) {
                        browserViewModel.captureTabThumbnail(activeTabKey, webViews[activeTabKey])
                    }
                    syncTabsToDb(immediate = true)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            runCatching { context.unregisterReceiver(screenReceiver) }
            resumeIdleWebViewsAfterScreenOn()
            lifecycleOwner.lifecycle.removeObserver(observer)
            browserMainHandler.removeCallbacksAndMessages(null)
            syncTabsToDb(immediate = true)
            browserViewModel.mediaController.stopAndClear(sendJsStop = false)
            standbyWebView?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.removeAllViews()
                    wv.destroy()
                }
            }
            standbyWebView = null
            webViews.values.forEach { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.removeAllViews()
                    wv.destroy()
                }
            }
            webViews.clear()
            webViewLruOrder.clear()
            screenOffPausedKeys.clear()
            tabLoadedFlags.clear()
            tabLastUserTapAt.clear()
            tabUserInitiatedNavInFlight.clear()
            tabDesktopViewportInjected.clear()
        }
    }
    LaunchedEffect(pendingUrl, tabsInitialized) {
        if (!tabsInitialized) return@LaunchedEffect
        val target = pendingUrl ?: return@LaunchedEffect
        tylosViewModel.consumePendingBrowserUrl()
        val current = activeTab
        if (current != null) {
            tabPageUrls[current.key] = target
            tabPageHosts[current.key] = normalizeHost(target)
            tabLoadedFlags[current.key] = false
            tabLastUserTapAt[current.key] = SystemClock.elapsedRealtime()
            tabUserInitiatedNavInFlight[current.key] = true
            browserViewModel.clearMediaForTab(current.key)
            updateTab(current.key) {
                it.copy(
                    url = target,
                    blockedCount = 0,
                    redirectOriginUrl = null,
                    savedWebViewBundle = null
                )
            }
            urlInput = target
            rawBarHidePx = 0f
            webViews[current.key]?.loadUrl(target)
            syncTabsToDb()
        } else {
            openNewTab(target)
        }
    }
    BackHandler(
        enabled = customFullscreenView != null ||
                isEditingAddress ||
                findState.isVisible ||
                (activeTab != null && !activeTab.isStartPage)
    ) {
        when {
            customFullscreenView != null -> {
                exitHtmlFullscreen()
            }
            isEditingAddress -> {
                isEditingAddress = false
                urlInput = activeTab?.let { addressBarValueFor(it) }.orEmpty()
                focusManager.clearFocus()
            }
            findState.isVisible -> {
                closeFindInPage()
            }
            activeTab?.isReaderMode == true -> {
                webViews[activeTab.key]?.evaluateJavascript(BrowserPowerTools.EXIT_READER_MODE_JS, null)
                updateTab(activeTab.key) { it.copy(isReaderMode = false) }
            }
            activeTab != null && !activeTab.isStartPage -> {
                val wv = webViews[activeTab.key]
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else if (isZenMode) {
                    isZenMode = false
                    rawBarHidePx = 0f
                } else {
                    navigateTo(TYLOS_HOME_URL)
                }
            }
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        if (refreshTargetId != null) {
            Surface(color = MaterialTheme.colorScheme.tertiaryContainer) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.browser_refresh_mode_banner),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        val currentUrl = activeTab?.url?.takeIf { !activeTab.isStartPage } ?: return@TextButton
                        val originPage = activeTab.redirectOriginUrl ?: currentUrl
                        val cookie = captureFrozenCookie(currentUrl, originPage)
                        val ua = webViews[activeTab.key]?.settings?.userAgentString
                        tylosViewModel.enqueueDownload(
                            rawUrl = currentUrl,
                            userAgent = ua,
                            referer = originPage,
                            cookie = cookie,
                            originPageUrl = originPage
                        )
                        onNavigateToDownloads()
                    }) {
                        Text(stringResource(R.string.action_use_current_link))
                    }
                    IconButton(
                        onClick = { tylosViewModel.cancelBrowserRefreshMode() },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.common_cancel),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = findState.isVisible && activeTab != null && !activeTab.isStartPage,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut()
        ) {
            FindInPageBar(
                state = findState,
                onQueryChange = { q ->
                    findState = findState.copy(query = q)
                    val wv = activeTab?.let { webViews[it.key] }
                    if (wv != null) {
                        if (q.isBlank()) {
                            wv.clearMatches()
                            findState = findState.copy(activeMatchOrdinal = 0, numberOfMatches = 0)
                        } else {
                            wv.findAllAsync(q)
                        }
                    }
                },
                onPrevious = { activeTab?.let { webViews[it.key]?.findNext(false) } },
                onNext = { activeTab?.let { webViews[it.key]?.findNext(true) } },
                onClose = { closeFindInPage() }
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .onSizeChanged { viewportSize = it }
        ) {
        if (activeTab != null) {
            if (activeTab.isStartPage) {
                val speedDialItems by browserViewModel.speedDialItems.collectAsState()
                val mostVisitedSites by browserViewModel.mostVisitedSites.collectAsState()
                val liveStartColorPreview by browserViewModel.liveStartColorPreview.collectAsState()
                val topClearance = if (barPosition == BrowserBarPosition.TOP) 64.dp else 12.dp
                val bottomClearance = animatedBottomNavClearance + if (barPosition == BrowserBarPosition.BOTTOM) 88.dp else 20.dp
                BrowserStartPage(
                    settings = appSettings,
                    liveColorPreview = liveStartColorPreview,
                    barPosition = barPosition,
                    adBlockLevel = adBlockLevel,
                    sessionBlockedCount = totalBlockedTrackers.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    selectedEngine = searchEngine,
                    speedDialItems = speedDialItems,
                    mostVisitedSites = mostVisitedSites,
                    favicons = favicons,
                    hasActiveDownloads = hasActiveDownloads,
                    provideActiveDownloads = {
                        val current by tylosViewModel.activeDownloads.collectAsState()
                        current
                    },
                    totalLiveSpeed = {
                        val speeds by tylosViewModel.liveSpeeds.collectAsState()
                        speeds.values.sum()
                    },
                    contentPadding = PaddingValues(top = topClearance, bottom = bottomClearance),
                        onRequestFavicon = { browserViewModel.requestFavicon(it) },
                        onSelectEngine = { browserViewModel.setDefaultSearchEngine(it.name) },
                        onOpenFocusSearch = { openFocusSearch() },
                        onSearchOrNavigate = { navigateTo(it) },
                        onPasteFromClipboard = { tylosViewModel.readClipboardUrlOnUserTap() },
                        onEmptyClipboardNotice = { tylosViewModel.showBanner(emptyClipboardMsg) },
                        onAddSpeedDialClick = { showAddSpeedDialDialog = true },
                        onEditSpeedDialClick = { editingSpeedDialItem = it },
                        onPinMostVisited = { browserViewModel.pinMostVisitedToSpeedDial(it) },
                        onOpenShield = { showShieldSheet = true },
                        onOpenDownloads = onNavigateToDownloads,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    key(activeTab.key, activeTab.renderGeneration) {
                        val tabKey = activeTab.key
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                webViews[tabKey] ?: (standbyWebView?.also { standbyWebView = null } ?: WebView(ctx)).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    val cm = CookieManager.getInstance()
                                    cm.setAcceptCookie(true)
                                    cm.setAcceptThirdPartyCookies(this, true)

                                    addJavascriptInterface(
                                        BrowserMediaJsBridge(
                                            tabKey = tabKey,
                                            webView = this,
                                            controller = browserViewModel.mediaController
                                        ),
                                        BrowserMediaBridge.JS_INTERFACE_NAME
                                    )

                                    this.settings.apply {
                                        javaScriptEnabled = appSettings.browserJavaScriptEnabled
                                        domStorageEnabled = true
                                        databaseEnabled = true
                                        cacheMode = WebSettings.LOAD_DEFAULT
                                        useWideViewPort = true
                                        loadWithOverviewMode = true
                                        builtInZoomControls = true
                                        displayZoomControls = false
                                        textZoom = appSettings.browserTextZoomPercent
                                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                        setSupportMultipleWindows(true)
                                        javaScriptCanOpenWindowsAutomatically = true
                                        if (activeTab.isDesktop) {
                                            userAgentString = buildDesktopUserAgent(ctx)
                                        }
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                            safeBrowsingEnabled = true
                                        }
                                    }
                                    applyWebDarkMode(this, enabled = latestSettings.browserForceDarkWeb, isAppDark = latestIsDarkUi)

                                    @Suppress("ClickableViewAccessibility")
                                    setOnTouchListener { _, event ->
                                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                                            tabLastUserTapAt[tabKey] = SystemClock.elapsedRealtime()
                                        }
                                        false
                                    }
                                    setOnLongClickListener { view ->
                                    val wv = view as? WebView ?: return@setOnLongClickListener false
                                        val hit = wv.hitTestResult
                                        val extra = hit.extra?.takeIf { it.isNotBlank() }
                                        when (hit.type) {
                                            WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                                                if (extra != null) {
                                                    longPressTarget = WebLongPressTarget(linkUrl = extra)
                                                    true
                                                } else false
                                            }
                                            WebView.HitTestResult.IMAGE_TYPE -> {
                                                if (extra != null) {
                                                    longPressTarget = WebLongPressTarget(imageUrl = extra)
                                                    true
                                                } else false
                                            }
                                            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                                                val handler = Handler(Looper.getMainLooper()) { msg ->
                                                    val href = msg.data.getString("url")?.takeIf { it.isNotBlank() }
                                                    val title = msg.data.getString("title")?.takeIf { it.isNotBlank() }
                                                    val src = msg.data.getString("src")?.takeIf { it.isNotBlank() } ?: extra
                                                    if (href != null || src != null) {
                                                        longPressTarget = WebLongPressTarget(
                                                            linkUrl = href,
                                                            imageUrl = src,
                                                            title = title
                                                        )
                                                    }
                                                    true
                                                }
                                                wv.requestFocusNodeHref(handler.obtainMessage())
                                                true
                                            }
                                            else -> false
                                        }
                                    }
                                    setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                                        if (activeTabKey == tabKey) {
                                            findState = findState.copy(
                                                activeMatchOrdinal = activeMatchOrdinal,
                                                numberOfMatches = numberOfMatches
                                            )
                                        }
                                    }
                                    setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                                        if (activeTabKey != tabKey) return@setOnScrollChangeListener
                                        val shouldShowTop = scrollY > 450
                                        if (showScrollToTopChip != shouldShowTop) {
                                            showScrollToTopChip = shouldShowTop
                                        }
                                        val dy = scrollY - oldScrollY
                                        if (scrollY <= 24) {
                                            scrollDeltaAccum[0] = 0f
                                            if (rawBarHidePx != 0f) rawBarHidePx = 0f
                                        } else {
                                            val sameDir = (dy > 0 && scrollDeltaAccum[0] >= 0f) ||
                                                    (dy < 0 && scrollDeltaAccum[0] <= 0f)
                                            scrollDeltaAccum[0] = if (sameDir) scrollDeltaAccum[0] + dy else dy.toFloat()
                                            if (scrollDeltaAccum[0] > maxHidePx * 0.65f && rawBarHidePx != maxHidePx) {
                                                rawBarHidePx = maxHidePx
                                                scrollDeltaAccum[0] = 0f
                                            } else if (scrollDeltaAccum[0] < -maxHidePx * 0.35f && rawBarHidePx != 0f) {
                                                rawBarHidePx = 0f
                                                scrollDeltaAccum[0] = 0f
                                            }
                                        }
                                    }
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldInterceptRequest(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): WebResourceResponse? {
                                            if (request == null) return null

                                            val pageUrl = tabPageUrls[tabKey]
                                            val pageHost = tabPageHosts[tabKey]

                                            browserViewModel.notifyRequestObservers(tabKey, pageUrl, request)
                                            if (browserViewModel.adBlockEngine.shouldBlockRequest(request, pageHost)) {
                                                browserViewModel.recordBlockedTracker()
                                                val counter = pendingBlockedByTab[tabKey]
                                                    ?: AtomicInteger(0).also { pendingBlockedByTab.putIfAbsent(tabKey, it) }
                                                        .let { pendingBlockedByTab[tabKey]!! }
                                                counter.incrementAndGet()
                                                if (blockedFlushScheduled.compareAndSet(false, true)) {
                                                    browserMainHandler.postDelayed({
                                                        blockedFlushScheduled.set(false)
                                                        pendingBlockedByTab.keys.toList().forEach { k ->
                                                            val delta = pendingBlockedByTab[k]?.getAndSet(0) ?: 0
                                                            if (delta > 0) {
                                                                updateTab(k) { it.copy(blockedCount = it.blockedCount + delta) }
                                                            }
                                                        }
                                                    }, 260L)
                                                }
                                                return browserViewModel.adBlockEngine.createBlockedResponse()
                                            }
                                            return super.shouldInterceptRequest(view, request)
                                        }
                                        override fun onReceivedHttpAuthRequest(
                                            view: WebView?,
                                            handler: HttpAuthHandler?,
                                            host: String?,
                                            realm: String?
                                        ) {
                                            if (!tylosViewModel.handleWebViewProxyAuth(host, realm, handler)) {
                                                super.onReceivedHttpAuthRequest(view, handler, host, realm)
                                            }
                                        }
                                        override fun shouldOverrideUrlLoading(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): Boolean {
                                            val target = request?.url?.toString() ?: return false
                                            if (MagnetUriParser.isMagnetUri(target)) {
                                                onOpenMagnet(target)
                                                return true
                                            }
                                            if (!(target.startsWith("http://", true) || target.startsWith("https://", true))) {
                                                return true
                                            }
                                            val isRedirect = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && request.isRedirect
                                            val hasGesture = request.hasGesture()
                                            val nowElapsed = SystemClock.elapsedRealtime()
                                            val lastTapAt = tabLastUserTapAt[tabKey] ?: 0L
                                            val recentTapWindowMs = if (isRedirect) 10_000L else 3_000L
                                            val wasRecentTap = lastTapAt > 0L && (nowElapsed - lastTapAt) <= recentTapWindowMs
                                            val isUserNavInFlight = tabUserInitiatedNavInFlight[tabKey] == true
                                            val currentPageUrl = tabPageUrls[tabKey]
                                            val nowWall = System.currentTimeMillis()
                                            val targetHost = normalizeHost(target)
                                            val allowedUrlUntil = allowedRedirectUrls[target]
                                            val allowedHostUntil = if (targetHost.isNotEmpty()) allowedRedirectHosts[targetHost] else null
                                            val userExplicitlyAllowed =
                                                (allowedUrlUntil != null && allowedUrlUntil >= nowWall) ||
                                                        (allowedHostUntil != null && allowedHostUntil >= nowWall)
                                            if (userExplicitlyAllowed) {
                                                allowedRedirectUrls.remove(target)
                                                tabUserInitiatedNavInFlight[tabKey] = true
                                            } else if (request.isForMainFrame &&
                                                browserViewModel.adBlockEngine.shouldBlockRedirectTrap(
                                                    targetUrl = target,
                                                    pageUrl = currentPageUrl,
                                                    isUserGesture = hasGesture,
                                                    isRedirect = isRedirect,
                                                    isPageAlreadyLoaded = tabLoadedFlags[tabKey] == true,
                                                    wasRecentUserInteraction = wasRecentTap,
                                                    isUserInitiatedNav = isUserNavInFlight
                                                )
                                            ) {
                                                browserViewModel.recordBlockedTracker()
                                                updateTab(tabKey) { it.copy(blockedCount = it.blockedCount + 1) }
                                                browserMainHandler.post {
                                                    if (activeTabKey == tabKey) {
                                                        blockedRedirect = BlockedRedirectNotice(
                                                            tabKey = tabKey,
                                                            url = target,
                                                            host = targetHost
                                                        )
                                                    }
                                                }
                                                return true
                                            }
                                            if (request.isForMainFrame && (hasGesture || wasRecentTap)) {
                                                tabUserInitiatedNavInFlight[tabKey] = true
                                            }
                                            if (latestSettings.browserForceHttps &&
                                                request.isForMainFrame &&
                                                target.startsWith("http://", true)
                                            ) {
                                                val upgraded = "https://${target.substring(7)}"
                                                tabUserInitiatedNavInFlight[tabKey] = true
                                                view?.loadUrl(upgraded)
                                                return true
                                            }
                                            if (isRedirect) {
                                                val existingOrigin = tabs.firstOrNull { it.key == tabKey }?.redirectOriginUrl
                                                    ?: tabs.firstOrNull { it.key == tabKey }?.url
                                                updateTab(tabKey) { it.copy(redirectOriginUrl = existingOrigin) }
                                            } else {
                                                updateTab(tabKey) { it.copy(redirectOriginUrl = null) }
                                            }
                                            return false
                                        }
                                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                            super.onPageStarted(view, url, favicon)
                                            if (!url.isNullOrBlank()) {
                                                tabLoadedFlags[tabKey] = false
                                                tabDesktopViewportInjected[tabKey] = false
                                                val prevHost = tabPageHosts[tabKey]
                                                val newHost = normalizeHost(url)
                                                tabPageUrls[tabKey] = url
                                                tabPageHosts[tabKey] = newHost
                                                val resetCounter = prevHost != null && prevHost != newHost
                                                if (resetCounter) {
                                                    browserViewModel.mediaController.onTabNavigated(tabKey)
                                                    browserViewModel.clearMediaForTab(tabKey)
                                                }
                                                updateTab(tabKey) {
                                                    it.copy(
                                                        url = url,
                                                        isLoading = true,
                                                        blockedCount = if (resetCounter) 0 else it.blockedCount,
                                                        canGoBack = view?.canGoBack() == true,
                                                        canGoForward = view?.canGoForward() == true,
                                                        isReaderMode = false
                                                    )
                                                }
                                                if (activeTabKey == tabKey) {
                                                    if (!isEditingAddress) urlInput = url
                                                    rawBarHidePx = 0f
                                                    activeTabProgress = 12
                                                    showScrollToTopChip = false
                                                }
                                            }
                                        }
                                        override fun doUpdateVisitedHistory(
                                            view: WebView?,
                                            url: String?,
                                            isReload: Boolean
                                        ) {
                                            super.doUpdateVisitedHistory(view, url, isReload)
                                            if (!url.isNullOrBlank() &&
                                                (url.startsWith("http://", true) || url.startsWith("https://", true))
                                            ) {
                                                val prevUrl = tabPageUrls[tabKey]
                                                val pathChanged = prevUrl != null &&
                                                        prevUrl.substringBefore('#') != url.substringBefore('#')
                                                tabPageUrls[tabKey] = url
                                                tabPageHosts[tabKey] = normalizeHost(url)
                                                updateTab(tabKey) {
                                                    it.copy(
                                                        url = url,
                                                        canGoBack = view?.canGoBack() == true,
                                                        canGoForward = view?.canGoForward() == true
                                                    )
                                                }
                                                if (activeTabKey == tabKey && !isEditingAddress) {
                                                    urlInput = url
                                                }
                                                if (pathChanged && view != null) {
                                                    if (tabs.firstOrNull { it.key == tabKey }?.isDesktop == true) {
                                                        view.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
                                                    }
                                                    val ua = view.settings.userAgentString
                                                    view.postDelayed({
                                                        browserViewModel.mediaController.installObserverIfEnabled(view)
                                                        view.evaluateJavascript(MediaGrabber.DOM_SCAN_JS) { raw ->
                                                            browserViewModel.onDomMediaScanned(
                                                                tabKey = tabKey,
                                                                pageUrl = url,
                                                                pageTitle = view.title.orEmpty(),
                                                                rawEvalResult = raw,
                                                                userAgent = ua
                                                            )
                                                        }
                                                    }, 800L)
                                                }
                                            }
                                        }
                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            super.onPageFinished(view, url)
                                            val title = view?.title.orEmpty()
                                            if (!url.isNullOrBlank()) {
                                                tabLoadedFlags[tabKey] = true
                                                tabUserInitiatedNavInFlight[tabKey] = false
                                                tabPageUrls[tabKey] = url
                                                tabPageHosts[tabKey] = normalizeHost(url)
                                                updateTab(tabKey) {
                                                    it.copy(
                                                        url = url,
                                                        title = title.ifBlank { it.title },
                                                        isLoading = false,
                                                        canGoBack = view?.canGoBack() == true,
                                                        canGoForward = view?.canGoForward() == true
                                                    )
                                                }
                                                if (activeTabKey == tabKey) {
                                                    if (!isEditingAddress) urlInput = url
                                                    activeTabProgress = 100
                                                }
                                                browserViewModel.recordHistory(title, url, isPrivate = false)
                                                view?.let { wv ->
                                                    if (tabs.firstOrNull { it.key == tabKey }?.isDesktop == true) {
                                                        wv.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
                                                        tabDesktopViewportInjected[tabKey] = true
                                                    }
                                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                                        latestSettings.browserForceDarkWeb && !latestIsDarkUi
                                                    ) {
                                                        wv.evaluateJavascript(FORCE_DARK_FALLBACK_ON_JS, null)
                                                    }
                                                    browserViewModel.mediaController.installObserverIfEnabled(wv)
                                                    val ua = wv.settings.userAgentString
                                                    wv.postDelayed({
                                                        if (tabPageUrls[tabKey] == url) {
                                                            wv.evaluateJavascript(MediaGrabber.DOM_SCAN_JS) { raw ->
                                                                browserViewModel.onDomMediaScanned(
                                                                    tabKey = tabKey,
                                                                    pageUrl = url,
                                                                    pageTitle = title,
                                                                    rawEvalResult = raw,
                                                                    userAgent = ua
                                                                )
                                                            }
                                                        }
                                                    }, 320L)
                                                }
                                                syncTabsToDb(dirtyKey = tabKey)
                                            }
                                        }
                                        override fun onRenderProcessGone(
                                            view: WebView?,
                                            detail: RenderProcessGoneDetail?
                                        ): Boolean {
                                            browserViewModel.mediaController.onTabClosed(tabKey)
                                            webViews.remove(tabKey)
                                            webViewLruOrder.remove(tabKey)
                                            view?.apply {
                                                stopLoading()
                                                removeAllViews()
                                                destroy()
                                            }
                                            updateTab(tabKey) {
                                                it.copy(
                                                    isLoading = false,
                                                    progress = 100,
                                                    savedWebViewBundle = null,
                                                    renderGeneration = it.renderGeneration + 1
                                                )
                                            }
                                            return true
                                        }
                                    }
                                    webChromeClient = object : WebChromeClient() {
                                        override fun onShowCustomView(
                                            view: View?,
                                            callback: CustomViewCallback?
                                        ) {
                                            if (view == null) {
                                                callback?.onCustomViewHidden()
                                                return
                                            }
                                            customFullscreenCallback?.onCustomViewHidden()
                                            customFullscreenView = view
                                            customFullscreenCallback = callback
                                        }

                                        override fun onHideCustomView() {
                                            exitHtmlFullscreen()
                                        }
                                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                            if (activeTabKey == tabKey) {
                                                activeTabProgress = newProgress
                                            }
                                            val loadingNow = newProgress in 1..99
                                            val existing = tabs.firstOrNull { it.key == tabKey }
                                            if (existing != null && existing.isLoading != loadingNow) {
                                                updateTab(tabKey) { it.copy(isLoading = loadingNow) }
                                            }
                                            if (existing?.isDesktop == true &&
                                                newProgress in 30..90 &&
                                                tabDesktopViewportInjected[tabKey] != true &&
                                                view != null
                                            ) {
                                                tabDesktopViewportInjected[tabKey] = true
                                                view.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
                                            }
                                        }
                                        override fun onReceivedTitle(view: WebView?, title: String?) {
                                            if (!title.isNullOrBlank()) {
                                                updateTab(tabKey) { it.copy(title = title) }
                                                syncTabsToDb(dirtyKey = tabKey)
                                            }
                                        }
                                        override fun onCreateWindow(
                                            view: WebView?,
                                            isDialog: Boolean,
                                            isUserGesture: Boolean,
                                            resultMsg: Message?
                                        ): Boolean {
                                            val pageHost = tabPageHosts[tabKey]
                                            val hit = view?.hitTestResult
                                            val hitUrl = if (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) hit.extra else null
                                            if (browserViewModel.adBlockEngine.shouldBlockPopup(
                                                    targetUrl = hitUrl,
                                                    pageHostOrUrl = pageHost,
                                                    isUserGesture = isUserGesture
                                                )
                                            ) {
                                                browserViewModel.recordBlockedTracker()
                                                updateTab(tabKey) { it.copy(blockedCount = it.blockedCount + 1) }
                                                if (!hitUrl.isNullOrBlank() &&
                                                    (hitUrl.startsWith("http://", true) || hitUrl.startsWith("https://", true))
                                                ) {
                                                    if (activeTabKey == tabKey) {
                                                        blockedRedirect = BlockedRedirectNotice(
                                                            tabKey = tabKey,
                                                            url = hitUrl,
                                                            host = normalizeHost(hitUrl)
                                                        )
                                                    }
                                                } else {
                                                    tylosViewModel.showBanner(popupBlockedMsg)
                                                }
                                                return false
                                            }
                                            if (!hitUrl.isNullOrBlank() &&
                                                (hitUrl.startsWith("http://", true) || hitUrl.startsWith("https://", true))
                                            ) {
                                                openNewTab(hitUrl)
                                                tylosViewModel.showBanner(popupOpenedMsg)
                                                return true
                                            }
                                            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                            val temp = WebView(ctx).apply {
                                                webViewClient = object : WebViewClient() {
                                                    override fun shouldOverrideUrlLoading(
                                                        v: WebView?,
                                                        req: WebResourceRequest?
                                                    ): Boolean {
                                                        val popupUrl = req?.url?.toString()
                                                        if (!popupUrl.isNullOrBlank()) {
                                                            if (browserViewModel.adBlockEngine.shouldBlockPopup(
                                                                    targetUrl = popupUrl,
                                                                    pageHostOrUrl = pageHost,
                                                                    isUserGesture = isUserGesture
                                                                )
                                                            ) {
                                                                browserViewModel.recordBlockedTracker()
                                                                updateTab(tabKey) { it.copy(blockedCount = it.blockedCount + 1) }
                                                                if ((popupUrl.startsWith("http://", true) || popupUrl.startsWith("https://", true)) &&
                                                                    activeTabKey == tabKey
                                                                ) {
                                                                    blockedRedirect = BlockedRedirectNotice(
                                                                        tabKey = tabKey,
                                                                        url = popupUrl,
                                                                        host = normalizeHost(popupUrl)
                                                                    )
                                                                } else {
                                                                    tylosViewModel.showBanner(popupBlockedMsg)
                                                                }
                                                            } else {
                                                                openNewTab(popupUrl)
                                                                tylosViewModel.showBanner(popupOpenedMsg)
                                                            }
                                                        }
                                                        v?.apply {
                                                            stopLoading()
                                                            destroy()
                                                        }
                                                        return true
                                                    }
                                                }
                                            }
                                            transport.webView = temp
                                            resultMsg.sendToTarget()
                                            return true
                                        }
                                    }
                                    setDownloadListener { dlUrl, userAgent, contentDisposition, mimetype, _ ->
                                        val tabSnapshot = tabs.firstOrNull { it.key == tabKey }
                                        val refererUrl = tabSnapshot?.redirectOriginUrl ?: tabSnapshot?.url
                                        val fromDisposition = SmartAutoRenamer.extractFromDisposition(contentDisposition)
                                        val guessed = when {
                                            !fromDisposition.isNullOrBlank() ->
                                                SmartAutoRenamer.repairName(fromDisposition, dlUrl, mimetype)
                                            else ->
                                                SmartAutoRenamer.inferFromUrl(
                                                    rawUrl = dlUrl,
                                                    extractUrlParams = latestSettings.autoRenameExtractUrlParams,
                                                    mimeType = mimetype
                                                ) ?: URLUtil.guessFileName(dlUrl, contentDisposition, mimetype)
                                                    .takeUnless { it == "downloadfile.bin" }
                                                    ?.let { SmartAutoRenamer.repairName(it, dlUrl, mimetype) }
                                                    .orEmpty()
                                        }
                                        val originPageUrl = tabSnapshot?.url?.takeIf { !tabSnapshot.isStartPage } ?: refererUrl
                                        val cookie = captureFrozenCookie(dlUrl, originPageUrl)
                                        val (originHost, _) = CapabilityProber.parseHostAndPath(refererUrl ?: dlUrl)
                                        if (latestRefreshTargetId != null) {
                                            tylosViewModel.enqueueDownload(
                                                rawUrl = dlUrl,
                                                customFileName = guessed,
                                                userAgent = userAgent,
                                                referer = refererUrl,
                                                originHost = originHost,
                                                cookie = cookie,
                                                originPageUrl = originPageUrl
                                            )
                                            onNavigateToDownloads()
                                        } else {
                                            intercepted = InterceptedDownload(
                                                url = dlUrl,
                                                fileName = guessed,
                                                userAgent = userAgent,
                                                referer = refererUrl,
                                                originHost = originHost,
                                                cookie = cookie,
                                                isPrivate = false,
                                                originPageUrl = originPageUrl
                                            )
                                        }
                                    }
                                    webViews[tabKey] = this
                                    touchWebViewLru(tabKey)
                                    pruneLiveWebViews()
                                    val pendingBundle = activeTab.savedWebViewBundle
                                    if (pendingBundle != null && restoreState(pendingBundle) != null) {
                                        updateTab(tabKey) {
                                            it.copy(
                                                savedWebViewBundle = null,
                                                canGoBack = canGoBack(),
                                                canGoForward = canGoForward()
                                            )
                                        }
                                    } else {
                                        loadUrl(activeTab.url)
                                    }
                                }
                            }
                        )
                    }
                }
            }
            val barAlignment = if (barPosition == BrowserBarPosition.BOTTOM) {
                Alignment.BottomCenter
            } else {
                Alignment.TopCenter
            }
            val activeBlockedRedirect = blockedRedirect?.takeIf {
                activeTab != null && !activeTab.isStartPage && it.tabKey == activeTab.key
            }
            val showWebDockedStrip = activeTab != null &&
                    !activeTab.isStartPage &&
                    !isEditingAddress &&
                    (activeTabMedia.isNotEmpty() || hasActiveDownloads || showScrollToTopChip)

            val dockedStatusStrip: @Composable () -> Unit = {
                androidx.compose.animation.AnimatedVisibility(
                    visible = activeBlockedRedirect != null && !isEditingAddress,
                    enter = fadeIn() + slideInVertically { if (barPosition == BrowserBarPosition.BOTTOM) it / 2 else -it / 2 },
                    exit = fadeOut() + slideOutVertically { if (barPosition == BrowserBarPosition.BOTTOM) it / 2 else -it / 2 }
                ) {
                    activeBlockedRedirect?.let { notice ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                            shadowElevation = 0.dp,
                            tonalElevation = 0.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                ShieldVectorIcon(
                                    active = true,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = buildString {
                                        append(stringResource(R.string.browser_redirect_blocked))
                                        if (notice.host.isNotBlank()) {
                                            append(" · ")
                                            append(LatinText.host(notice.host))
                                        }
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = {
                                        val allowUntil = System.currentTimeMillis() + 10_000L
                                        allowedRedirectUrls[notice.url] = allowUntil
                                        if (notice.host.isNotBlank()) {
                                            allowedRedirectHosts[notice.host] = allowUntil
                                        }
                                        blockedRedirect = null
                                        navigateTo(notice.url)
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.browser_redirect_open),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                IconButton(
                                    onClick = { blockedRedirect = null },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.common_close),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = showWebDockedStrip,
                    enter = fadeIn() + slideInVertically { if (barPosition == BrowserBarPosition.BOTTOM) it / 2 else -it / 2 },
                    exit = fadeOut() + slideOutVertically { if (barPosition == BrowserBarPosition.BOTTOM) it / 2 else -it / 2 }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (hasActiveDownloads) {
                            CompactWebLiveTransferChip(
                                provideActiveDownloads = {
                                    val current by tylosViewModel.activeDownloads.collectAsState()
                                    current
                                },
                                totalLiveSpeed = {
                                    val speeds by tylosViewModel.liveSpeeds.collectAsState()
                                    speeds.values.sum()
                                },
                                onClick = onNavigateToDownloads,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        if (activeTabMedia.isNotEmpty()) {
                            FloatingMediaGrabberPill(
                                count = activeTabMedia.size,
                                onClick = {
                                    activeTab?.let { tab ->
                                        val wv = webViews[tab.key]
                                        if (wv != null) {
                                            val ua = wv.settings.userAgentString
                                            wv.evaluateJavascript(MediaGrabber.DOM_SCAN_JS) { raw ->
                                                browserViewModel.onDomMediaScanned(
                                                    tabKey = tab.key,
                                                    pageUrl = tab.url,
                                                    pageTitle = tab.title,
                                                    rawEvalResult = raw,
                                                    userAgent = ua
                                                )
                                                browserViewModel.probeMediaForTab(tab.key, tab.title)
                                            }
                                        } else {
                                            browserViewModel.probeMediaForTab(tab.key, tab.title)
                                        }
                                    }
                                    showMediaGrabberSheet = true
                                }
                            )
                        }
                        if (showScrollToTopChip) {
                            Surface(
                                onClick = {
                                    activeTab?.let { tab ->
                                        webViews[tab.key]?.apply {
                                            evaluateJavascript("window.scrollTo({top: 0, behavior: 'smooth'});", null)
                                            scrollTo(0, 0)
                                        }
                                    }
                                    showScrollToTopChip = false
                                    rawBarHidePx = 0f
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                                shadowElevation = 4.dp,
                                modifier = Modifier.size(34.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowUp,
                                        contentDescription = stringResource(R.string.browser_scroll_to_top),
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (!isEditingAddress && !isZenMode) {
                Column(
                    modifier = Modifier
                        .align(barAlignment)
                        .fillMaxWidth()
                        .graphicsLayer {
                            val hidePx = animatedBarHidePxState.value
                            translationY = if (barPosition == BrowserBarPosition.BOTTOM) hidePx else -hidePx
                        }
                        .padding(
                            start = 12.dp,
                            end = 12.dp,
                            top = if (barPosition == BrowserBarPosition.TOP) 8.dp else 0.dp,
                            bottom = if (barPosition == BrowserBarPosition.BOTTOM) {
                                animatedBottomNavClearance + 10.dp
                            } else {
                                0.dp
                            }
                        ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (barPosition == BrowserBarPosition.BOTTOM) {
                        dockedStatusStrip()
                    }
                    FloatingCapsuleOmnibox(
                        activeTab = activeTab,
                        loadingProgress = activeTabProgress,
                        tabsCount = tabs.size.coerceAtLeast(1),
                        tabBadgePulseKey = tabBadgePulseKey,
                        urlInput = urlInput,
                        isEditing = false,
                        barPosition = barPosition,
                        searchEngine = searchEngine,
                        showStartPageSearch = appSettings.browserStartShowSearch,
                        sessionBlockedCount = totalBlockedTrackers.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        adBlockLevel = adBlockLevel,
                        isSiteAllowlisted = isCurrentSiteAllowlisted,
                        isBookmarked = isCurrentBookmarked,
                        forceDarkEnabled = appSettings.browserForceDarkWeb,
                        textZoomPercent = appSettings.browserTextZoomPercent,
                        showOverflowMenu = showOverflowMenu,
                        onCollapseToZen = {
                            if (activeTab != null && !activeTab.isStartPage) {
                                showOverflowMenu = false
                                isZenMode = true
                                rawBarHidePx = 0f
                            }
                        },
                        onSelectSearchEngine = { browserViewModel.setDefaultSearchEngine(it.name) },
                        onExtractPageLinks = {
                            val tab = activeTab ?: return@FloatingCapsuleOmnibox
                            val wv = webViews[tab.key] ?: return@FloatingCapsuleOmnibox
                            wv.evaluateJavascript(BrowserPowerTools.HARVEST_LINKS_JS) { raw ->
                                val parsed = BrowserPowerTools.parseHarvestedLinks(raw)
                                if (parsed.isEmpty()) {
                                    tylosViewModel.showBanner(harvesterNoneMsg)
                                } else {
                                    harvestedLinks = parsed
                                }
                            }
                        },
                        onToggleReaderMode = {
                            val tab = activeTab ?: return@FloatingCapsuleOmnibox
                            val wv = webViews[tab.key] ?: return@FloatingCapsuleOmnibox
                            val script = if (tab.isReaderMode) {
                                BrowserPowerTools.EXIT_READER_MODE_JS
                            } else {
                                BrowserPowerTools.buildReaderModeJs(isDark = isDarkUi)
                            }
                            wv.evaluateJavascript(script) { raw ->
                                val status = raw?.trim()?.removeSurrounding("\"")
                                when {
                                    tab.isReaderMode || status == "OFF" ->
                                        updateTab(tab.key) { it.copy(isReaderMode = false) }
                                    status == "ON" ->
                                        updateTab(tab.key) { it.copy(isReaderMode = true) }
                                    else ->
                                        tylosViewModel.showBanner(readerEmptyMsg)
                                }
                            }
                        },
                        onAdjustTextZoom = { nextPercent ->
                            browserViewModel.setTextZoomPercent(nextPercent)
                        },
                        onCopyCleanUrl = {
                            val currentUrl = activeTab?.url?.takeIf { !activeTab.isStartPage } ?: return@FloatingCapsuleOmnibox
                            val cleaned = BrowserUrlCleaner.clean(currentUrl)
                            TechnicalClipboard.copyTechnical(
                                context = context,
                                label = clipboardUrlLabel,
                                rawValue = cleaned,
                                kind = TechnicalClipboard.Kind.URL
                            )
                            tylosViewModel.showBanner(cleanLinkCopiedMsg)
                        },
                        onShareCleanUrl = {
                            val currentUrl = activeTab?.url?.takeIf { !activeTab.isStartPage } ?: return@FloatingCapsuleOmnibox
                            val cleaned = BrowserUrlCleaner.clean(currentUrl)
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, activeTab.title)
                                putExtra(Intent.EXTRA_TEXT, cleaned)
                            }
                            runCatching {
                                context.startActivity(Intent.createChooser(shareIntent, activeTab.title))
                            }
                        },
                        onUrlInputChange = { urlInput = it },
                        onStartEditing = { openFocusSearch() },
                        onCancelEditing = {
                            isEditingAddress = false
                            urlInput = activeTab?.let { addressBarValueFor(it) }.orEmpty()
                            focusManager.clearFocus()
                        },
                        onSubmitUrl = { navigateTo(urlInput) },
                        onReloadOrStop = {
                            val tab = activeTab ?: return@FloatingCapsuleOmnibox
                            val wv = webViews[tab.key] ?: return@FloatingCapsuleOmnibox
                            if (tab.isLoading) wv.stopLoading() else wv.reload()
                        },
                        onShieldClick = { showShieldSheet = true },
                        onTabsClick = {
                            activeTab?.let { browserViewModel.captureTabThumbnail(it.key, webViews[it.key]) }
                            showTabSwitcher = true
                        },
                        onSwipeTab = { step -> switchTabRelative(step) },
                        onBack = { activeTab?.let { webViews[it.key]?.goBack() } },
                        onForward = { activeTab?.let { webViews[it.key]?.goForward() } },
                        onHome = { navigateTo(TYLOS_HOME_URL) },
                        onToggleBookmark = {
                            val tab = activeTab ?: return@FloatingCapsuleOmnibox
                            if (!tab.isStartPage) browserViewModel.toggleBookmark(tab.title, tab.url)
                        },
                        onOverflowToggle = { showOverflowMenu = it },
                        onNewTab = { openNewTab(TYLOS_HOME_URL) },
                        onOpenBookmarks = { showBookmarksSheet = true },
                        onOpenFindInPage = {
                            if (activeTab != null && !activeTab.isStartPage) {
                                findState = FindInPageState(isVisible = true)
                            }
                        },
                        onToggleDesktop = {
                            val tab = activeTab ?: return@FloatingCapsuleOmnibox
                            if (!tab.isStartPage) {
                                val nextDesktop = !tab.isDesktop
                                updateTab(tab.key) { it.copy(isDesktop = nextDesktop) }
                                webViews[tab.key]?.let { wv ->
                                    wv.settings.useWideViewPort = true
                                    wv.settings.loadWithOverviewMode = true
                                    wv.settings.userAgentString = if (nextDesktop) {
                                        buildDesktopUserAgent(context)
                                    } else {
                                        WebSettings.getDefaultUserAgent(context)
                                    }
                                    val currentUrl = wv.url?.takeIf { it.isNotBlank() } ?: tab.url
                                    val targetUrl = if (nextDesktop) rewriteMobileUrlToDesktop(currentUrl) else currentUrl
                                    tabLoadedFlags[tab.key] = false
                                    tabDesktopViewportInjected[tab.key] = false
                                    tabUserInitiatedNavInFlight[tab.key] = true
                                    if (targetUrl != currentUrl) {
                                        tabPageUrls[tab.key] = targetUrl
                                        tabPageHosts[tab.key] = normalizeHost(targetUrl)
                                        wv.loadUrl(targetUrl, mapOf("Cache-Control" to "no-cache"))
                                    } else {
                                        wv.reload()
                                    }
                                }
                                syncTabsToDb()
                            }
                        },
                        onToggleForceDark = {
                            browserViewModel.setForceDarkWeb(!appSettings.browserForceDarkWeb)
                        },
                        onToggleBarPosition = {
                            val next = if (barPosition == BrowserBarPosition.BOTTOM) {
                                BrowserBarPosition.TOP
                            } else {
                                BrowserBarPosition.BOTTOM
                            }
                            rawBarHidePx = 0f
                            browserViewModel.setBarPosition(next)
                        },
                        onOpenCustomizeStartPage = { showCustomizeSheet = true },
                        onOpenBrowserSettings = { showBrowserSettingsSheet = true },
                        onOpenPrivateWindow = {
                            context.startActivity(
                                PrivateBrowserActivity.createIntent(
                                    context = context,
                                    initialUrl = activeTab?.url?.takeIf { !activeTab.isStartPage },
                                    defaultTreeUri = appSettings.defaultDestinationTreeUri
                                )
                            )
                        },
                        onCloseAllTabs = { closeAllTabs() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (barPosition == BrowserBarPosition.TOP) {
                        dockedStatusStrip()
                    }
                }
            }
            if (isZenMode && !isEditingAddress && activeTab != null && !activeTab.isStartPage && customFullscreenView == null) {
                DraggableZenBubble(
                    viewportSize = viewportSize,
                    barPosition = barPosition,
                    tabsCount = tabs.size.coerceAtLeast(1),
                    mediaCount = activeTabMedia.size,
                    mediaStateFlow = browserViewModel.mediaController.mediaState,
                    onExpand = {
                        isZenMode = false
                        rawBarHidePx = 0f
                    },
                    onToggleMediaPlayPause = { browserViewModel.mediaController.togglePlayPause() },
                    onOpenMediaGrabber = {
                        val wv = webViews[activeTab.key]
                        if (wv != null) {
                            val ua = wv.settings.userAgentString
                            wv.evaluateJavascript(MediaGrabber.DOM_SCAN_JS) { raw ->
                                browserViewModel.onDomMediaScanned(
                                    tabKey = activeTab.key,
                                    pageUrl = activeTab.url,
                                    pageTitle = activeTab.title,
                                    rawEvalResult = raw,
                                    userAgent = ua
                                )
                                browserViewModel.probeMediaForTab(activeTab.key, activeTab.title)
                            }
                        } else {
                            browserViewModel.probeMediaForTab(activeTab.key, activeTab.title)
                        }
                        showMediaGrabberSheet = true
                    }
                )
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = isEditingAddress,
                enter = fadeIn(animationSpec = tween(140)),
                exit = fadeOut(animationSpec = tween(120)),
                modifier = Modifier.fillMaxSize()
            ) {
                val history by browserViewModel.browserHistory.collectAsState()
                BrowserSearchOverlay(
                    initialQuery = urlInput,
                    searchEngine = searchEngine,
                    clipboardUrl = overlayClipboardUrl,
                    bookmarks = bookmarks,
                    history = history,
                    onSelectEngine = { browserViewModel.setDefaultSearchEngine(it.name) },
                    onSubmit = { query -> navigateTo(query) },
                    onDownloadUrl = { dlUrl ->
                        isEditingAddress = false
                        focusManager.clearFocus()
                        if (MagnetUriParser.isMagnetUri(dlUrl)) {
                            onOpenMagnet(dlUrl)
                        } else {
                            val (originHost, _) = CapabilityProber.parseHostAndPath(dlUrl)
                            val inferred = tylosViewModel.inferInitialFileName(dlUrl)
                            intercepted = InterceptedDownload(
                                url = dlUrl,
                                fileName = inferred,
                                userAgent = null,
                                referer = null,
                                originHost = originHost,
                                cookie = null,
                                isPrivate = false
                            )
                        }
                    },
                    onPasteRequest = { tylosViewModel.readClipboardTextOnUserTap() },
                    onEmptyClipboard = { tylosViewModel.showBanner(emptyClipboardMsg) },
                    onDismiss = {
                        isEditingAddress = false
                        urlInput = activeTab?.let { addressBarValueFor(it) }.orEmpty()
                        focusManager.clearFocus()
                    }
                )
            }
        }
    }
    if (showTabSwitcher) {
        VisualTabGridSheet(
            tabs = tabs,
            activeTabKey = activeTab?.key.orEmpty(),
            thumbnailVersion = thumbnailVersion,
            getThumbnail = { browserViewModel.getTabThumbnail(it) },
            favicons = favicons,
            currentPageUrl = activeTab?.url?.takeIf { !activeTab.isStartPage },
            onRequestFavicon = { browserViewModel.requestFavicon(it) },
            undoRecord = lastClosedTabUndo,
            onSelectTab = { selectTab(it) },
            onCloseTab = { closeTab(it) },
            onUndoCloseTab = { undoCloseTab() },
            onDismissUndo = { lastClosedTabUndo = null },
            onNewTab = { openNewTab(TYLOS_HOME_URL) },
            onOpenPrivateWindow = { targetUrl ->
                context.startActivity(
                    PrivateBrowserActivity.createIntent(
                        context = context,
                        initialUrl = targetUrl,
                        defaultTreeUri = appSettings.defaultDestinationTreeUri
                    )
                )
            },
            onCloseOtherTabs = { closeOtherTabs() },
            onCloseAllTabs = { closeAllTabs() },
            onDismiss = {
                showTabSwitcher = false
                lastClosedTabUndo = null
            }
        )
    }
    if (showShieldSheet) {
        SiteShieldSheet(
            host = activeHost,
            blockedCount = if (activeTab?.isStartPage == true) {
                totalBlockedTrackers.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else {
                activeTab?.blockedCount ?: 0
            },
            adBlockLevel = adBlockLevel,
            isSiteAllowlisted = isCurrentSiteAllowlisted,
            blockPopups = appSettings.browserBlockPopups,
            forceHttps = appSettings.browserForceHttps,
            onDismiss = { showShieldSheet = false },
            onToggleSiteAllowlist = {
                if (activeHost.isNotBlank()) {
                    browserViewModel.toggleSiteShieldAllowlist(activeHost)
                    activeTab?.let { webViews[it.key]?.reload() }
                }
            },
            onSelectLevel = { level ->
                browserViewModel.setAdBlockLevel(level)
                activeTab?.let { if (!it.isStartPage) webViews[it.key]?.reload() }
            },
            onTogglePopups = { browserViewModel.setBlockPopups(it) },
            onToggleForceHttps = { browserViewModel.setForceHttps(it) },
            totalBlockedCount = totalBlockedTrackers
        )
    }
    if (showCustomizeSheet) {
        StartPageCustomizeSheet(
            settings = appSettings,
            onDismiss = {
                browserViewModel.updateLiveStartColorPreview(null)
                showCustomizeSheet = false
            },
            onPreviewColorChange = { browserViewModel.updateLiveStartColorPreview(it) },
            onSelectBgMode = { browserViewModel.setStartBgMode(it) },
            onSelectGradient = { browserViewModel.setStartGradientPreset(it) },
            onSetCustomColorHex = { hex, mode -> browserViewModel.setStartCustomColorHex(hex, mode) },
            onSetCustomGradientColors = { topHex, bottomHex ->
                browserViewModel.setStartCustomGradientColors(topHex, bottomHex)
            },
            onPickWallpaperUri = { browserViewModel.importStartPageWallpaper(it) },
            onRemoveWallpaper = { browserViewModel.clearStartPageWallpaper() },
            onDimChange = { browserViewModel.setStartWallpaperDim(it) },
            onBlurChange = { browserViewModel.setStartWallpaperBlur(it) },
            onToggleBrand = { browserViewModel.setStartShowBrand(it) },
            onToggleSearch = { browserViewModel.setStartShowSearch(it) },
            onToggleSpeedDial = { browserViewModel.setStartShowSpeedDial(it) },
            onToggleLiveTransfers = { browserViewModel.setStartShowLiveTransfers(it) }
        )
    }
    if (showBrowserSettingsSheet) {
        BrowserSettingsSheet(
            settings = appSettings,
            onDismiss = { showBrowserSettingsSheet = false },
            onSetBarPosition = {
                rawBarHidePx = 0f
                browserViewModel.setBarPosition(it)
            },
            onSetSearchEngine = { browserViewModel.setDefaultSearchEngine(it.name) },
            onSetAdBlockLevel = { level ->
                browserViewModel.setAdBlockLevel(level)
                activeTab?.let { if (!it.isStartPage) webViews[it.key]?.reload() }
            },
            onSetBlockPopups = { browserViewModel.setBlockPopups(it) },
            onSetForceHttps = { browserViewModel.setForceHttps(it) },
            onSetForceDarkWeb = { browserViewModel.setForceDarkWeb(it) },
            onSetJavaScriptEnabled = { browserViewModel.setJavaScriptEnabled(it) },
            onSetDesktopDefault = { browserViewModel.setDesktopDefault(it) },
            onSetMediaNotificationEnabled = { browserViewModel.setMediaNotificationEnabled(it) },
            onRemoveAllowlistedHost = { browserViewModel.toggleSiteShieldAllowlist(it) },
            onOpenCustomizeStartPage = { showCustomizeSheet = true },
            onClearBrowsingData = { clearCache, clearCookies, clearHistory ->
                browserViewModel.clearBrowsingData(
                    clearCache = clearCache,
                    clearCookies = clearCookies,
                    clearHistory = clearHistory,
                    activeWebViews = webViews.values
                )
            }
        )
    }
    if (showMediaGrabberSheet && activeTab != null) {
        MediaGrabberSheet(
            mediaItems = activeTabMedia,
            isProbing = isProbingMedia,
            onRescan = {
                val tab = activeTab
                browserViewModel.prepareMediaRescan(tab.key, tab.url)
                val wv = webViews[tab.key]
                if (wv != null) {
                    val ua = wv.settings.userAgentString
                    wv.evaluateJavascript(MediaGrabber.DOM_SCAN_JS) { raw ->
                        browserViewModel.onDomMediaScanned(
                            tabKey = tab.key,
                            pageUrl = tab.url,
                            pageTitle = tab.title,
                            rawEvalResult = raw,
                            userAgent = ua
                        )
                        browserViewModel.probeMediaForTab(tab.key, tab.title)
                    }
                } else {
                    browserViewModel.probeMediaForTab(tab.key, tab.title)
                }
            },
            onDownloadMedia = { media ->
                browserViewModel.registerPendingArtwork(activeTab.key, media)
                val originPageUrl = media.pageUrl?.takeIf { it.isNotBlank() }
                    ?: activeTab.url.takeIf { !activeTab.isStartPage }
                val frozenCookie = media.cookie?.takeIf { it.isNotBlank() }
                    ?: captureFrozenCookie(media.url, originPageUrl)
                val effectiveReferer = media.referer?.takeIf { it.isNotBlank() } ?: originPageUrl
                val effectiveUa = media.userAgent?.takeIf { it.isNotBlank() }
                    ?: webViews[activeTab.key]?.settings?.userAgentString
                val (originHost, _) = CapabilityProber.parseHostAndPath(effectiveReferer ?: media.url)
                if (refreshTargetId != null) {
                    tylosViewModel.enqueueDownload(
                        rawUrl = media.url,
                        customFileName = media.title,
                        userAgent = effectiveUa,
                        referer = effectiveReferer,
                        originHost = originHost,
                        cookie = frozenCookie,
                        originPageUrl = originPageUrl
                    )
                    onNavigateToDownloads()
                } else {
                    intercepted = InterceptedDownload(
                        url = media.url,
                        fileName = media.title,
                        userAgent = effectiveUa,
                        referer = effectiveReferer,
                        originHost = originHost,
                        cookie = frozenCookie,
                        isPrivate = false,
                        originPageUrl = originPageUrl
                    )
                }
            },
            onCopiedLink = { tylosViewModel.showBanner(linkCopiedMsg) },
            onDismiss = { showMediaGrabberSheet = false },
            onSelectVariant = { itemId, variantUrl ->
                browserViewModel.selectMediaVariant(activeTab.key, itemId, variantUrl)
            }
        )
    }
    if (showAddSpeedDialDialog || editingSpeedDialItem != null) {
        SpeedDialEditDialog(
            editingItem = editingSpeedDialItem,
            onDismiss = {
                showAddSpeedDialDialog = false
                editingSpeedDialItem = null
            },
            onSave = { title, url ->
                browserViewModel.upsertSpeedDialItem(
                    existingId = editingSpeedDialItem?.id,
                    title = title,
                    rawUrl = url
                )
                showAddSpeedDialDialog = false
                editingSpeedDialItem = null
            },
            onDelete = editingSpeedDialItem?.let { item ->
                {
                    browserViewModel.deleteSpeedDialItem(item.id)
                    editingSpeedDialItem = null
                }
            }
        )
    }
    // 7. Intercepted Download Handoff -> AddDownloadDialog (preserved contract)
    intercepted?.let { dl ->
        AddDownloadDialog(
            initialUrl = dl.url,
            initialFileName = dl.fileName,
            initialUserAgent = dl.userAgent,
            initialReferer = dl.referer,
            initialOriginHost = dl.originHost,
            initialCookie = dl.cookie,
            initialIsPrivate = dl.isPrivate,
            initialOriginPageUrl = dl.originPageUrl,
            viewModel = tylosViewModel,
            onOpenMagnet = onOpenMagnet,
            onDismiss = { intercepted = null }
        )
    }

    // 7b. Smart Long-Press Context Sheet
    longPressTarget?.let { target ->
        fun handoffDirectDownload(rawUrl: String) {
            if (MagnetUriParser.isMagnetUri(rawUrl)) {
                onOpenMagnet(rawUrl)
                return
            }
            val tab = activeTab
            val ua = tab?.let { webViews[it.key]?.settings?.userAgentString }
            val referer = tab?.url?.takeIf { !tab.isStartPage }
            val cookie = captureFrozenCookie(rawUrl, referer)
            val (originHost, _) = CapabilityProber.parseHostAndPath(referer ?: rawUrl)
            val inferred = tylosViewModel.inferInitialFileName(rawUrl)
            if (refreshTargetId != null) {
                tylosViewModel.enqueueDownload(
                    rawUrl = rawUrl,
                    customFileName = inferred,
                    userAgent = ua,
                    referer = referer,
                    originHost = originHost,
                    cookie = cookie,
                    originPageUrl = referer
                )
                onNavigateToDownloads()
            } else {
                intercepted = InterceptedDownload(
                    url = rawUrl,
                    fileName = inferred,
                    userAgent = ua,
                    referer = referer,
                    originHost = originHost,
                    cookie = cookie,
                    isPrivate = false,
                    originPageUrl = referer
                )
            }
        }
        SmartContextSheet(
            target = target,
            onDownloadTurbo = { handoffDirectDownload(it) },
            onOpenInBackgroundTab = { openBackgroundTab(it) },
            onOpenInNewTab = { openNewTab(it) },
            onSaveImage = { handoffDirectDownload(it) },
            onCopyCleanLink = { clean ->
                TechnicalClipboard.copyTechnical(
                    context = context,
                    label = clipboardUrlLabel,
                    rawValue = clean,
                    kind = TechnicalClipboard.Kind.URL
                )
                tylosViewModel.showBanner(cleanLinkCopiedMsg)
            },
            onShareCleanLink = { clean ->
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, clean)
                }
                runCatching { context.startActivity(Intent.createChooser(shareIntent, clean)) }
            },
            onDismiss = { longPressTarget = null }
        )
    }
    harvestedLinks?.let { links ->
        val allDownloadsSnapshot by tylosViewModel.allDownloads.collectAsState()
        val harvestedSizes by browserViewModel.harvestedSizes.collectAsState()
        val isProbingHarvested by browserViewModel.isProbingHarvested.collectAsState()
        val existingDownloadUrls = remember(allDownloadsSnapshot) {
            allDownloadsSnapshot.mapTo(HashSet()) { it.url.trim().substringBefore('#') }
        }
        LaunchedEffect(links) {
            val tab = activeTab
            browserViewModel.probeHarvestedLinks(
                links = links,
                referer = tab?.url?.takeIf { !tab.isStartPage },
                userAgent = tab?.let { webViews[it.key]?.settings?.userAgentString }
            )
        }
        PageLinkHarvesterSheet(
            links = links,
            existingDownloadUrls = existingDownloadUrls,
            probedSizes = harvestedSizes,
            isProbingSizes = isProbingHarvested,
            onSendToBulkDownload = { selectedUrls ->
                browserViewModel.clearHarvestedProbes()
                val tab = activeTab
                val originPage = tab?.url?.takeIf { !tab.isStartPage }
                val ua = tab?.let { webViews[it.key]?.settings?.userAgentString }
                val magnets = selectedUrls.filter { MagnetUriParser.isMagnetUri(it) }
                val httpUrls = selectedUrls.filterNot { MagnetUriParser.isMagnetUri(it) }
                if (httpUrls.isNotEmpty()) {
                    if (refreshTargetId != null && httpUrls.size == 1) {
                        val freshUrl = httpUrls.first()
                        val frozenCookie = captureFrozenCookie(freshUrl, originPage)
                        val (originHost, _) = CapabilityProber.parseHostAndPath(originPage ?: freshUrl)
                        tylosViewModel.enqueueDownload(
                            rawUrl = freshUrl,
                            userAgent = ua,
                            referer = originPage,
                            originHost = originHost,
                            cookie = frozenCookie,
                            originPageUrl = originPage
                        )
                        onNavigateToDownloads()
                    } else {
                        val cookiesMap = buildMap<String, String> {
                            httpUrls.forEach { linkUrl ->
                                captureFrozenCookie(linkUrl, originPage)?.let { c ->
                                    put(linkUrl, c)
                                    put(linkUrl.trim().substringBefore('#'), c)
                                }
                            }
                        }
                        harvestedSessionSnapshot = BrowserSessionSnapshot(
                            originPageUrl = originPage,
                            referer = originPage,
                            userAgent = ua,
                            cookiesByUrl = cookiesMap
                        )
                        harvestedBulkText = httpUrls.joinToString("\n")
                    }
                } else if (magnets.isNotEmpty()) {
                    onOpenMagnet(magnets.first())
                }
            },
            onDismiss = {
                browserViewModel.clearHarvestedProbes()
                harvestedLinks = null
            }
        )
    }

    harvestedBulkText?.let { bulk ->
        val snap = harvestedSessionSnapshot
        BulkAddDialog(
            initialText = bulk,
            viewModel = tylosViewModel,
            initialOriginPageUrl = snap?.originPageUrl,
            initialReferer = snap?.referer,
            initialUserAgent = snap?.userAgent,
            initialCookiesByUrl = snap?.cookiesByUrl.orEmpty(),
            onDismiss = {
                harvestedBulkText = null
                harvestedSessionSnapshot = null
            }
        )
    }
    // 7d. True HTML5 Fullscreen Video Overlay
    customFullscreenView?.let { fsView ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    FrameLayout(ctx).apply {
                        (fsView.parent as? ViewGroup)?.removeView(fsView)
                        addView(
                            fsView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                },
                onRelease = { container ->
                    container.removeAllViews()
                }
            )
        }
    }
    // 8. Bookmarks & History Dialog
    if (showBookmarksSheet) {
        val history by browserViewModel.browserHistory.collectAsState()
        AlertDialog(
            onDismissRequest = { showBookmarksSheet = false },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.browser_bookmarks_and_history))
                    if (activeTab != null && !activeTab.isStartPage) {
                        TextButton(onClick = {
                            browserViewModel.addBookmark(activeTab.title, activeTab.url)
                        }) {
                            Text(stringResource(R.string.action_bookmark_page))
                        }
                    }
                }
            },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (bookmarks.isNotEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.browser_bookmarks),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        items(bookmarks, key = { "bm_${it.id}" }) { bm ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        navigateTo(bm.url)
                                        showBookmarksSheet = false
                                    }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(BidiText.auto(bm.title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        LatinText.url(bm.url),
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(onClick = { browserViewModel.deleteBookmark(bm.id) }) {
                                    Icon(Icons.Default.Delete, contentDescription = null)
                                }
                            }
                        }
                    }

                    if (history.isNotEmpty()) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    stringResource(R.string.browser_history),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                TextButton(onClick = { browserViewModel.clearBrowserHistory() }) {
                                    Text(stringResource(R.string.action_clear))
                                }
                            }
                        }
                        items(history.take(25), key = { "hist_${it.id}" }) { h ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        navigateTo(h.url)
                                        showBookmarksSheet = false
                                    }
                                    .padding(vertical = 4.dp)
                            ) {
                                Text(BidiText.auto(h.title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    LatinText.url(h.url),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBookmarksSheet = false }) {
                    Text(stringResource(R.string.common_close))
                }
            }
        )
    }
}
@Composable
private fun FloatingCapsuleOmnibox(
    activeTab: BrowserTabUiState?,
    loadingProgress: Int,
    tabsCount: Int,
    tabBadgePulseKey: Int,
    urlInput: String,
    isEditing: Boolean,
    barPosition: BrowserBarPosition,
    searchEngine: BrowserSearchEngine,
    showStartPageSearch: Boolean,
    sessionBlockedCount: Int,
    adBlockLevel: AdBlockLevel,
    isSiteAllowlisted: Boolean,
    isBookmarked: Boolean,
    forceDarkEnabled: Boolean,
    textZoomPercent: Int,
    showOverflowMenu: Boolean,
    onCollapseToZen: () -> Unit,
    onSelectSearchEngine: (BrowserSearchEngine) -> Unit,
    onExtractPageLinks: () -> Unit,
    onToggleReaderMode: () -> Unit,
    onAdjustTextZoom: (Int) -> Unit,
    onCopyCleanUrl: () -> Unit,
    onShareCleanUrl: () -> Unit,
    onUrlInputChange: (String) -> Unit,
    onStartEditing: () -> Unit,
    onCancelEditing: () -> Unit,
    onSubmitUrl: () -> Unit,
    onReloadOrStop: () -> Unit,
    onShieldClick: () -> Unit,
    onTabsClick: () -> Unit,
    onSwipeTab: (Int) -> Unit,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onHome: () -> Unit,
    onToggleBookmark: () -> Unit,
    onOverflowToggle: (Boolean) -> Unit,
    onNewTab: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenFindInPage: () -> Unit,
    onToggleDesktop: () -> Unit,
    onToggleForceDark: () -> Unit,
    onToggleBarPosition: () -> Unit,
    onOpenCustomizeStartPage: () -> Unit,
    onOpenBrowserSettings: () -> Unit,
    onOpenPrivateWindow: () -> Unit,
    onCloseAllTabs: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(isEditing) {
        if (isEditing) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    val isStartPage = activeTab == null || activeTab.isStartPage
    val isMinimalTopStartBar = isStartPage && barPosition == BrowserBarPosition.TOP && showStartPageSearch && !isEditing
    val isSecure = !isStartPage && activeTab.url.startsWith("https://", ignoreCase = true)
    val shieldActive = adBlockLevel != AdBlockLevel.OFF && !isSiteAllowlisted
    val blockedCount = if (isStartPage) sessionBlockedCount else (activeTab?.blockedCount ?: 0)
    val progress = loadingProgress
    var dragXAccum by remember { mutableFloatStateOf(0f) }
    var dragYAccum by remember { mutableFloatStateOf(0f) }
    val swipePreviewOffsetX by animateFloatAsState(
        targetValue = (dragXAccum * 0.18f).coerceIn(-22f, 22f),
        animationSpec = tween(durationMillis = 80),
        label = "capsule_swipe_nudge"
    )

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = if (isMinimalTopStartBar) {
            Color.Transparent
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)
        },
        tonalElevation = if (isMinimalTopStartBar) 0.dp else 8.dp,
        shadowElevation = if (isMinimalTopStartBar) 0.dp else 10.dp,
        border = if (isMinimalTopStartBar) {
            null
        } else {
            BorderStroke(
                width = 1.dp,
                color = if (isEditing) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                }
            )
        },
        modifier = modifier
            .graphicsLayer { translationX = swipePreviewOffsetX }
            .pointerInput(isEditing, isRtl) {
                if (isEditing) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { dragXAccum = 0f },
                    onHorizontalDrag = { _, dragAmount -> dragXAccum += dragAmount },
                    onDragCancel = { dragXAccum = 0f },
                    onDragEnd = {
                        val threshold = 56.dp.toPx()
                        if (dragXAccum > threshold) {
                            onSwipeTab(if (isRtl) 1 else -1)
                        } else if (dragXAccum < -threshold) {
                            onSwipeTab(if (isRtl) -1 else 1)
                        }
                        dragXAccum = 0f
                    }
                )
            }
            .pointerInput(isEditing, barPosition) {
                if (isEditing) return@pointerInput
                detectVerticalDragGestures(
                    onDragStart = { dragYAccum = 0f },
                    onVerticalDrag = { _, dragAmount -> dragYAccum += dragAmount },
                    onDragCancel = { dragYAccum = 0f },
                    onDragEnd = {
                        val threshold = 48.dp.toPx()
                        val openTabs = if (barPosition == BrowserBarPosition.BOTTOM) {
                            dragYAccum < -threshold
                        } else {
                            dragYAccum > threshold
                        }
                        val collapseToEdge = !isStartPage && if (barPosition == BrowserBarPosition.BOTTOM) {
                            dragYAccum > threshold
                        } else {
                            dragYAccum < -threshold
                        }
                        when {
                            openTabs -> onTabsClick()
                            collapseToEdge -> onCollapseToZen()
                        }
                        dragYAccum = 0f
                    }
                )
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {

            if (isEditing) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(
                        onClick = onCancelEditing,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_cancel),
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    CompactSearchEngineChip(
                        selectedEngine = searchEngine,
                        onSelectEngine = onSelectSearchEngine,
                        compact = true
                    )

                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 38.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (urlInput.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.hint_search_or_url),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = urlInput,
                                onValueChange = onUrlInputChange,
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(onGo = { onSubmitUrl() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                            )
                        }
                    }

                    if (urlInput.isNotEmpty()) {
                        IconButton(
                            onClick = { onUrlInputChange("") },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.action_clear),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    FilledTonalIconButton(
                        onClick = onSubmitUrl,
                        enabled = urlInput.isNotBlank(),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = stringResource(R.string.action_start),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = if (isMinimalTopStartBar) 4.dp else 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!isStartPage) {
                        IconButton(
                            onClick = onBack,
                            enabled = activeTab.canGoBack,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.browser_back),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }

                    Surface(
                        onClick = onShieldClick,
                        shape = RoundedCornerShape(16.dp),
                        color = if (shieldActive) {
                            MaterialTheme.colorScheme.primary.copy(alpha = if (isMinimalTopStartBar) 0.18f else 0.14f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
                        },
                        border = if (isMinimalTopStartBar) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        } else null,
                        modifier = Modifier.height(34.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            ShieldVectorIcon(
                                active = shieldActive,
                                tint = if (shieldActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(16.dp)
                            )
                            if (blockedCount > 0) {
                                Text(
                                    text = LocaleNumbers.integer(locale).format(blockedCount.toLong()),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (shieldActive) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    }

                    if (isMinimalTopStartBar) {
                        Spacer(modifier = Modifier.weight(1f))
                    } else {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(18.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                .clickable(onClick = onStartEditing)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (isStartPage) {
                                CompactSearchEngineChip(
                                    selectedEngine = searchEngine,
                                    onSelectEngine = onSelectSearchEngine,
                                    compact = true
                                )
                            } else {
                                Icon(
                                    imageVector = if (isSecure) Icons.Default.Lock else Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = if (isSecure) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            Text(
                                text = when {
                                    isStartPage -> stringResource(R.string.hint_search_or_url)
                                    activeTab.displayHost.isNotBlank() -> LatinText.host(activeTab.displayHost)
                                    else -> LatinText.url(activeTab.url)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isStartPage) FontWeight.Normal else FontWeight.SemiBold,
                                color = if (isStartPage) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (!isStartPage) {
                                Icon(
                                    imageVector = if (activeTab.isLoading) Icons.Default.Close else Icons.Default.Refresh,
                                    contentDescription = stringResource(
                                        if (activeTab.isLoading) R.string.browser_stop else R.string.browser_reload
                                    ),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable(onClick = onReloadOrStop)
                                )
                            }
                        }
                    }
                    var pulseActive by remember { mutableStateOf(false) }
                    LaunchedEffect(tabBadgePulseKey) {
                        if (tabBadgePulseKey > 0) {
                            pulseActive = true
                            kotlinx.coroutines.delay(220L)
                            pulseActive = false
                        }
                    }
                    val tabBadgeScale by animateFloatAsState(
                        targetValue = if (pulseActive) 1.26f else 1f,
                        animationSpec = tween(durationMillis = 160),
                        label = "tab_badge_pulse"
                    )

                    Surface(
                        onClick = onTabsClick,
                        shape = RoundedCornerShape(11.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (isMinimalTopStartBar) 0.18f else 0.14f),
                        border = BorderStroke(1.4.dp, MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .size(34.dp)
                            .graphicsLayer {
                                scaleX = tabBadgeScale
                                scaleY = tabBadgeScale
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = LocaleNumbers.integer(locale).format(tabsCount.toLong()),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    if (!isStartPage) {
                        IconButton(
                            onClick = onCollapseToZen,
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                imageVector = if (barPosition == BrowserBarPosition.TOP) {
                                    Icons.Default.KeyboardArrowUp
                                } else {
                                    Icons.Default.KeyboardArrowDown
                                },
                                contentDescription = stringResource(R.string.browser_zen_collapse),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }

                    Box {
                        Surface(
                            onClick = { onOverflowToggle(true) },
                            shape = CircleShape,
                            color = if (isMinimalTopStartBar) {
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                            } else {
                                Color.Transparent
                            },
                            border = if (isMinimalTopStartBar) {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            } else null,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { onOverflowToggle(false) }
                        ) {
                            if (!isStartPage) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(
                                                if (activeTab.isLoading) R.string.browser_stop
                                                else R.string.browser_reload
                                            )
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = if (activeTab.isLoading) Icons.Default.Close else Icons.Default.Refresh,
                                            contentDescription = null
                                        )
                                    },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onReloadOrStop()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.browser_forward)) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null) },
                                    enabled = activeTab.canGoForward,
                                    onClick = {
                                        onOverflowToggle(false)
                                        onForward()
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(
                                                if (isBookmarked) R.string.browser_remove_bookmark
                                                else R.string.action_bookmark_page
                                            )
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.Star,
                                            contentDescription = null,
                                            tint = if (isBookmarked) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onToggleBookmark()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.browser_zen_collapse)) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = if (barPosition == BrowserBarPosition.TOP) {
                                                Icons.Default.KeyboardArrowUp
                                            } else {
                                                Icons.Default.KeyboardArrowDown
                                            },
                                            contentDescription = null
                                        )
                                    },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onCollapseToZen()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.browser_find_in_page)) },
                                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onOpenFindInPage()
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(R.string.browser_harvester_menu),
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    },
                                    leadingIcon = {
                                        DownloadArrowVectorIcon(
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onExtractPageLinks()
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(
                                                if (activeTab.isReaderMode) R.string.browser_reader_mode_exit
                                                else R.string.browser_reader_mode
                                            )
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.Info,
                                            contentDescription = null,
                                            tint = if (activeTab.isReaderMode) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    },
                                    trailingIcon = {
                                        if (activeTab.isReaderMode) {
                                            Icon(Icons.Default.Check, contentDescription = null)
                                        }
                                    },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onToggleReaderMode()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.browser_context_copy_clean)) },
                                    leadingIcon = {
                                        ClipboardVectorIcon(
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onCopyCleanUrl()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.browser_context_share_link)) },
                                    leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onShareCleanUrl()
                                    }
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.browser_text_zoom_label),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        FilledTonalIconButton(
                                            onClick = { onAdjustTextZoom((textZoomPercent - 10).coerceAtLeast(85)) },
                                            enabled = textZoomPercent > 85,
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Text("-", fontWeight = FontWeight.Bold)
                                        }
                                        Text(
                                            text = BidiText.ltr("${LocaleNumbers.integer(locale).format(textZoomPercent.toLong())}%"),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 4.dp)
                                        )
                                        FilledTonalIconButton(
                                            onClick = { onAdjustTextZoom((textZoomPercent + 10).coerceAtMost(150)) },
                                            enabled = textZoomPercent < 150,
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Text("+", fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_new_tab)) },
                                leadingIcon = { Icon(Icons.Default.Add, contentDescription = null) },
                                onClick = {
                                    onOverflowToggle(false)
                                    onNewTab()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_home)) },
                                leadingIcon = { Icon(Icons.Default.Home, contentDescription = null) },
                                onClick = {
                                    onOverflowToggle(false)
                                    onHome()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_bookmarks_and_history)) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
                                onClick = {
                                    onOverflowToggle(false)
                                    onOpenBookmarks()
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_force_dark_web)) },
                                leadingIcon = {
                                    MoonVectorIcon(
                                        tint = if (forceDarkEnabled) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                trailingIcon = {
                                    if (forceDarkEnabled) Icon(Icons.Default.Check, contentDescription = null)
                                },
                                onClick = {
                                    onOverflowToggle(false)
                                    onToggleForceDark()
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(
                                            if (barPosition == BrowserBarPosition.BOTTOM) {
                                                R.string.browser_move_bar_top
                                            } else {
                                                R.string.browser_move_bar_bottom
                                            }
                                        )
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (barPosition == BrowserBarPosition.BOTTOM) {
                                            Icons.Default.KeyboardArrowUp
                                        } else {
                                            Icons.Default.KeyboardArrowDown
                                        },
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    onOverflowToggle(false)
                                    onToggleBarPosition()
                                }
                            )
                            if (!isStartPage) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.browser_desktop_site)) },
                                    trailingIcon = {
                                        if (activeTab.isDesktop) {
                                            Icon(Icons.Default.Check, contentDescription = null)
                                        }
                                    },
                                    onClick = {
                                        onOverflowToggle(false)
                                        onToggleDesktop()
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_customize_start_page)) },
                                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                                onClick = {
                                    onOverflowToggle(false)
                                    onOpenCustomizeStartPage()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_settings)) },
                                leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                                onClick = {
                                    onOverflowToggle(false)
                                    onOpenBrowserSettings()
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_private_window)) },
                                leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) },
                                onClick = {
                                    onOverflowToggle(false)
                                    onOpenPrivateWindow()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browser_close_all_tabs)) },
                                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                                onClick = {
                                    onOverflowToggle(false)
                                    onCloseAllTabs()
                                }
                            )
                        }
                    }
                }
            }
            }

            if (!isStartPage && progress in 1..99) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Color.Transparent,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(2.5.dp)
                )
            }
        }
    }
}
@Composable
private fun CompactWebLiveTransferChip(
    provideActiveDownloads: @Composable () -> List<DownloadEntity>,
    totalLiveSpeed: @Composable () -> Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeDownloads = provideActiveDownloads()
    if (activeDownloads.isEmpty()) return
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val primaryColor = MaterialTheme.colorScheme.primary
    val totalSpeed = totalLiveSpeed()
    val totalKnown = activeDownloads.sumOf { it.totalBytes ?: 0L }
    val downloadedKnown = activeDownloads.sumOf {
        if ((it.totalBytes ?: 0L) > 0L) it.downloadedBytes.coerceAtMost(it.totalBytes!!) else 0L
    }
    val progress = if (totalKnown > 0L) {
        (downloadedKnown.toFloat() / totalKnown.toFloat()).coerceIn(0f, 1f)
    } else null

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
        border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.45f)),
        shadowElevation = 5.dp,
        modifier = modifier
    ) {
        Box(
            modifier = Modifier.clip(CircleShape)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = primaryColor,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = stringResource(
                        R.string.browser_live_pill_compact,
                        LocaleNumbers.integer(locale).format(activeDownloads.size.toLong()),
                        SpeedFormat.format(totalSpeed, locale)
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    color = primaryColor,
                    trackColor = Color.Transparent,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(2.dp)
                )
            }
        }
    }
}

@Composable
private fun FindInPageBar(
    state: FindInPageState,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (state.query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.browser_find_placeholder),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                BasicTextField(
                    value = state.query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onNext() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                )
            }

            if (state.query.isNotEmpty()) {
                val nf = LocaleNumbers.integer(locale)
                val current = if (state.numberOfMatches > 0) state.activeMatchOrdinal + 1 else 0
                Text(
                    text = BidiText.ltr("${nf.format(current.toLong())}/${nf.format(state.numberOfMatches.toLong())}"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(
                onClick = onPrevious,
                enabled = state.numberOfMatches > 0,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(Icons.Default.KeyboardArrowUp, contentDescription = null, modifier = Modifier.size(20.dp))
            }
            IconButton(
                onClick = onNext,
                enabled = state.numberOfMatches > 0,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(20.dp))
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.common_close),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
private const val FORCE_DARK_FALLBACK_ON_JS = """
    (function() {
        var id = '__tylos_force_dark_css';
        if (document.getElementById(id)) return;
        var st = document.createElement('style');
        st.id = id;
        st.textContent = 'html{filter:invert(0.92) hue-rotate(180deg)!important;background:#111!important;}img,video,picture,canvas,svg,iframe{filter:invert(1) hue-rotate(180deg)!important;}';
        (document.head || document.documentElement).appendChild(st);
    })();
"""

private const val FORCE_DARK_FALLBACK_OFF_JS = """
    (function() {
        var el = document.getElementById('__tylos_force_dark_css');
        if (el) el.remove();
    })();
"""

@Suppress("DEPRECATION")
private fun applyWebDarkMode(webView: WebView, enabled: Boolean, isAppDark: Boolean) {
    runCatching {
        webView.setBackgroundColor(
            if (isAppDark || enabled) android.graphics.Color.parseColor("#0B111A")
            else android.graphics.Color.WHITE
        )
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, enabled)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            WebSettingsCompat.setForceDark(
                webView.settings,
                if (enabled) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
            )
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
                WebSettingsCompat.setForceDarkStrategy(
                    webView.settings,
                    WebSettingsCompat.DARK_STRATEGY_PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING
                )
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (enabled && !isAppDark) {
                webView.evaluateJavascript(FORCE_DARK_FALLBACK_ON_JS, null)
            } else {
                webView.evaluateJavascript(FORCE_DARK_FALLBACK_OFF_JS, null)
            }
        }
    }
}
@Composable
private fun DraggableZenBubble(
    viewportSize: IntSize,
    barPosition: BrowserBarPosition,
    tabsCount: Int,
    mediaCount: Int,
    mediaStateFlow: StateFlow<BrowserMediaState?>,
    onExpand: () -> Unit,
    onToggleMediaPlayPause: () -> Unit,
    onOpenMediaGrabber: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val density = LocalDensity.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val mediaState by mediaStateFlow.collectAsState()

    val marginPx = with(density) { 12.dp.toPx() }
    var bubbleSize by remember { mutableStateOf(IntSize.Zero) }
    var initialized by remember { mutableStateOf(false) }
    var posX by remember { mutableFloatStateOf(marginPx) }
    var posY by remember { mutableFloatStateOf(marginPx) }
    var isDragging by remember { mutableStateOf(false) }

    val maxX = (viewportSize.width - bubbleSize.width - marginPx).coerceAtLeast(marginPx)
    val maxY = (viewportSize.height - bubbleSize.height - marginPx).coerceAtLeast(marginPx)

    LaunchedEffect(viewportSize, bubbleSize, barPosition) {
        if (viewportSize.width > 0 && viewportSize.height > 0 && bubbleSize.width > 0 && bubbleSize.height > 0) {
            if (!initialized) {
                posX = maxX
                posY = if (barPosition == BrowserBarPosition.TOP) marginPx else maxY
                initialized = true
            } else {
                posX = posX.coerceIn(marginPx, maxX)
                posY = posY.coerceIn(marginPx, maxY)
            }
        }
    }

    val animatedX by animateFloatAsState(
        targetValue = posX,
        animationSpec = tween(durationMillis = if (isDragging) 0 else 180),
        label = "zen_bubble_x"
    )
    val animatedY by animateFloatAsState(
        targetValue = posY,
        animationSpec = tween(durationMillis = if (isDragging) 0 else 180),
        label = "zen_bubble_y"
    )
    val drawX = if (isDragging) posX else animatedX
    val drawY = if (isDragging) posY else animatedY

    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        tonalElevation = 8.dp,
        shadowElevation = 8.dp,
        border = BorderStroke(1.2.dp, primaryColor.copy(alpha = 0.45f)),
        modifier = Modifier
            .offset { IntOffset(drawX.roundToInt(), drawY.roundToInt()) }
            .onSizeChanged { bubbleSize = it }
            .pointerInput(viewportSize, bubbleSize) {
                detectDragGestures(
                    onDragStart = { isDragging = true },
                    onDragCancel = { isDragging = false },
                    onDragEnd = {
                        isDragging = false
                        val mid = (marginPx + maxX) / 2f
                        posX = if (posX < mid) marginPx else maxX
                        posY = posY.coerceIn(marginPx, maxY)
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        posX = (posX + dragAmount.x).coerceIn(marginPx, maxX)
                        posY = (posY + dragAmount.y).coerceIn(marginPx, maxY)
                    }
                )
            }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onExpand)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = if (barPosition == BrowserBarPosition.TOP) {
                        Icons.Default.KeyboardArrowDown
                    } else {
                        Icons.Default.KeyboardArrowUp
                    },
                    contentDescription = stringResource(R.string.browser_zen_expand),
                    tint = primaryColor,
                    modifier = Modifier.size(18.dp)
                )
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(primaryColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = LocaleNumbers.integer(locale).format(tabsCount.toLong()),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = primaryColor
                    )
                }
            }
            mediaState?.let { currentMedia ->
                Surface(
                    onClick = onToggleMediaPlayPause,
                    shape = CircleShape,
                    color = primaryColor.copy(alpha = 0.16f),
                    modifier = Modifier.size(28.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (currentMedia.isPlaying) {
                            ZenPauseVectorIcon(
                                tint = primaryColor,
                                modifier = Modifier.size(13.dp)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = stringResource(R.string.browser_media_action_play),
                                tint = primaryColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
            if (mediaCount > 0) {
                Surface(
                    onClick = onOpenMediaGrabber,
                    shape = CircleShape,
                    color = primaryColor.copy(alpha = 0.14f),
                    modifier = Modifier.height(28.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        DownloadArrowVectorIcon(
                            tint = primaryColor,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = LocaleNumbers.integer(locale).format(mediaCount.toLong()),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = primaryColor
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ZenPauseVectorIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val barW = w * 0.28f
        val barH = h * 0.78f
        val top = (h - barH) / 2f
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.14f, top),
            size = Size(barW, barH),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.58f, top),
            size = Size(barW, barH),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
        )
    }
}
private const val DESKTOP_VIEWPORT_JS = """
    (function() {
        try {
            var targetWidth = 1280;
            var screenW = (window.screen && window.screen.width) ? window.screen.width : 390;
            var dpr = window.devicePixelRatio || 1;
            var cssScreenW = (screenW > 720 && dpr > 1.2) ? (screenW / dpr) : screenW;
            var scale = Math.max(0.25, Math.min(1, +(cssScreenW / targetWidth).toFixed(3)));
            var content = 'width=' + targetWidth + ', initial-scale=' + scale + ', minimum-scale=0.2, maximum-scale=5, user-scalable=yes';
            var metas = document.querySelectorAll('meta[name="viewport"], meta[name="Viewport"], meta[name="VIEWPORT"]');
            var targetMeta = null;
            for (var i = 0; i < metas.length; i++) {
                if (i === 0) targetMeta = metas[i];
                else if (metas[i].parentNode) metas[i].parentNode.removeChild(metas[i]);
            }
            if (!targetMeta) {
                targetMeta = document.createElement('meta');
                targetMeta.name = 'viewport';
                (document.head || document.documentElement).appendChild(targetMeta);
            }
            if (targetMeta.getAttribute('content') !== content) {
                targetMeta.setAttribute('content', content);
            }
        } catch (e) {}
    })();
"""

private fun buildDesktopUserAgent(context: Context): String {
    val defaultUa = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull().orEmpty()
    val chromeVer = Regex("""Chrome/(\d+\.\d+\.\d+\.\d+)""").find(defaultUa)?.groupValues?.getOrNull(1)
        ?: Regex("""Chrome/(\d+[\d.]*)""").find(defaultUa)?.groupValues?.getOrNull(1)
    return if (!chromeVer.isNullOrBlank()) {
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Safari/537.36"
    } else {
        BROWSER_DESKTOP_UA
    }
}

private fun rewriteMobileUrlToDesktop(rawUrl: String): String {
    val parsed = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return rawUrl
    val host = parsed.host?.lowercase(java.util.Locale.US) ?: return rawUrl
    val registrable = OriginScope.registrableDomain(rawUrl)?.lowercase(java.util.Locale.US)
    val desktopHost = when {
        host.startsWith("m.") && host != registrable -> host.removePrefix("m.")
        host.startsWith("mobile.") && host != registrable -> host.removePrefix("mobile.")
        host.contains(".m.") && host != registrable -> host.replaceFirst(".m.", ".")
        else -> host
    }
    if (desktopHost == host) return rawUrl
    return runCatching {
        val port = parsed.port
        val authority = if (port != -1) "$desktopHost:$port" else desktopHost
        parsed.buildUpon().encodedAuthority(authority).build().toString()
    }.getOrDefault(rawUrl)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}