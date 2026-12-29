package com.udm.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.util.LruCache
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udm.R
import com.udm.common.AppDispatchers
import com.udm.data.AppSettings
import com.udm.data.BookmarkEntity
import com.udm.data.BrowserDao
import com.udm.data.BrowserHistoryEntity
import com.udm.data.BrowserTabEntity
import com.udm.data.SettingsDataStore
import com.udm.download.AudioTagInjector
import com.udm.download.HlsPlaylistParser
import com.udm.network.CapabilityProber
import com.udm.torrent.MagnetUriParser
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.math.max

@HiltViewModel
class BrowserViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val browserDao: BrowserDao,
    private val settingsDataStore: SettingsDataStore,
    val adBlockEngine: AdBlockEngine,
    val mediaGrabber: MediaGrabber,
    val mediaController: BrowserMediaController,
    private val audioTagInjector: AudioTagInjector,
    private val capabilityProber: CapabilityProber,
    private val dispatchers: AppDispatchers
) : ViewModel() {
    val settings: StateFlow<AppSettings> = settingsDataStore.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    val speedDialItems: StateFlow<List<SpeedDialItem>> = settings
        .map { SpeedDialCodec.decode(it.browserSpeedDialJson) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SpeedDialCodec.defaultItems)

    val bookmarks: StateFlow<List<BookmarkEntity>> = browserDao.observeBookmarks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val browserHistory: StateFlow<List<BrowserHistoryEntity>> = browserDao.observeHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val mostVisitedSites: StateFlow<List<MostVisitedSite>> = browserHistory
        .map { entries ->
            entries
                .filter { it.url.startsWith("http://", true) || it.url.startsWith("https://", true) }
                .groupBy { normalizeHost(it.url) }
                .filterKeys { it.isNotBlank() }
                .map { (host, visits) ->
                    val latest = visits.maxByOrNull { it.visitedAt } ?: visits.first()
                    val cleanTitle = latest.title
                        .takeIf { it.isNotBlank() && !it.startsWith("http", true) }
                        ?.substringBefore(" - ")
                        ?.substringBefore(" | ")
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: host.substringBefore('.').replaceFirstChar { it.uppercase() }
                    MostVisitedSite(
                        host = host,
                        title = cleanTitle,
                        url = latest.url,
                        visitCount = visits.size
                    )
                }
                .sortedWith(compareByDescending<MostVisitedSite> { it.visitCount }.thenBy { it.host })
                .take(8)
        }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _liveStartColorPreview = MutableStateFlow<StartColorPreview?>(null)
    val liveStartColorPreview: StateFlow<StartColorPreview?> = _liveStartColorPreview.asStateFlow()

    private val _sessionBlockedCount = MutableStateFlow(0)
    val sessionBlockedCount: StateFlow<Int> = _sessionBlockedCount.asStateFlow()

    private val pendingBlockedDelta = AtomicLong(0L)
    private val _pendingBlockedFlow = MutableStateFlow(0L)
    private var flushBlockedJob: Job? = null

    val totalBlockedTrackers: StateFlow<Long> = combine(
        settings.map { it.browserTotalBlockedTrackers },
        _pendingBlockedFlow
    ) { persisted, pending -> persisted + pending }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val faviconCacheLock = Any()
    private val faviconCache = object : LruCache<String, Bitmap>(MAX_FAVICON_RAM_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
    }
    private val _favicons = MutableStateFlow(emptyMap<String, Bitmap>())
    val favicons = _favicons.asStateFlow()
    val grabbedMediaByTab = mediaGrabber.mediaByTab
    val isProbingMedia = mediaGrabber.isProbing

    private val _harvestedSizes = MutableStateFlow(mapOf("" to 0L) - "")
    val harvestedSizes = _harvestedSizes.asStateFlow()
    private val _isProbingHarvested = MutableStateFlow(false)
    val isProbingHarvested: StateFlow<Boolean> = _isProbingHarvested.asStateFlow()

    private var harvestedProbeJob: Job? = null
    private val inFlightFavicons = ConcurrentHashMap.newKeySet<String>()
    private val faviconDir: File by lazy {
        File(context.cacheDir, "browser_favicons").apply { mkdirs() }
    }
    private val faviconHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Thread-safe hook list for request sniffers such as Smart Media Grabber.
     */
    private val requestObservers = CopyOnWriteArrayList<BrowserRequestObserver>()

    /**
     * Bounded 0.25x scaled RGB_565 thumbnail cache (max ~6 MB) to avoid OOM in Visual Tab Grid.
     */
    private val thumbnailCache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val _thumbnailVersion = MutableStateFlow(0)
    val thumbnailVersion: StateFlow<Int> = _thumbnailVersion.asStateFlow()

    init {
        adBlockEngine.ensureLoadedAsync()
        registerRequestObserver(mediaGrabber)
        viewModelScope.launch {
            settingsDataStore.settings.collectLatest { s ->
                adBlockEngine.updateConfig(
                    level = AdBlockLevel.fromId(s.browserAdBlockLevel),
                    blockPopups = s.browserBlockPopups,
                    allowlistedHosts = s.browserShieldAllowlist
                )
                mediaController.setEnabled(s.browserMediaNotificationEnabled)
            }
        }
    }

    fun registerRequestObserver(observer: BrowserRequestObserver) {
        requestObservers.addIfAbsent(observer)
    }

    fun unregisterRequestObserver(observer: BrowserRequestObserver) {
        requestObservers.remove(observer)
    }

    fun notifyRequestObservers(
        tabKey: String,
        pageUrl: String?,
        request: WebResourceRequest
    ) {
        if (requestObservers.isEmpty()) return
        for (observer in requestObservers) {
            runCatching { observer.onResourceRequest(tabKey, pageUrl, request) }
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    fun recordBlockedTracker() {
        val pending = pendingBlockedDelta.incrementAndGet()
        _pendingBlockedFlow.value = pending
        _sessionBlockedCount.update { it + 1 }
        if (flushBlockedJob?.isActive != true) {
            flushBlockedJob = viewModelScope.launch(dispatchers.io) {
                delay(1_500L)
                val delta = pendingBlockedDelta.getAndSet(0L)
                if (delta > 0L) {
                    settingsDataStore.incrementBrowserBlockedTrackers(delta)
                    _pendingBlockedFlow.update { (it - delta).coerceAtLeast(0L) }
                }
            }
        }
    }

    // --- Smart Media Grabber Hooks ---
    fun onDomMediaScanned(
        tabKey: String,
        pageUrl: String?,
        pageTitle: String?,
        rawEvalResult: String?,
        userAgent: String?
    ) {
        mediaGrabber.onDomScanResult(tabKey, pageUrl, pageTitle, rawEvalResult, userAgent)
    }

    fun prepareMediaRescan(tabKey: String, currentPageUrl: String?) {
        mediaGrabber.prepareRescan(tabKey, currentPageUrl)
    }

    fun probeMediaForTab(tabKey: String, pageTitle: String? = null) {
        mediaGrabber.probeTabMedia(tabKey, pageTitle)
    }
    fun clearMediaForTab(tabKey: String) {
        mediaGrabber.clearTab(tabKey)
    }

    fun selectMediaVariant(tabKey: String, itemId: String, variantUrl: String) {
        mediaGrabber.selectHlsVariant(tabKey, itemId, variantUrl)
    }

    fun probeHarvestedLinks(
        links: List<HarvestedPageLink>,
        referer: String?,
        userAgent: String?
    ) {
        harvestedProbeJob?.cancel()
        _harvestedSizes.value = emptyMap()
        val targets = links
            .asSequence()
            .filter { item ->
                item.isDirectFile &&
                        (item.url.startsWith("http://", true) || item.url.startsWith("https://", true)) &&
                        !MagnetUriParser.isMagnetUri(item.url) &&
                        !HlsPlaylistParser.isHlsUrl(item.url)
            }
            .map { it.url }
            .distinct()
            .take(40)
            .toList()
        if (targets.isEmpty()) {
            _isProbingHarvested.value = false
            return
        }
        harvestedProbeJob = viewModelScope.launch(dispatchers.io) {
            _isProbingHarvested.value = true
            try {
                val gate = Semaphore(4)
                coroutineScope {
                    targets.map { url ->
                        async {
                            gate.withPermit {
                                val headers = buildMap<String, String> {
                                    userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
                                    referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
                                    runCatching { CookieManager.getInstance().getCookie(url) }
                                        .getOrNull()
                                        ?.takeIf { it.isNotBlank() }
                                        ?.let { put("Cookie", it) }
                                }
                                val size = capabilityProber.probeHeadLightweight(
                                    url = url,
                                    allowInsecureHttp = true,
                                    extraHeaders = headers
                                )
                                if (size != null && size > 0L) {
                                    _harvestedSizes.update { it + (url to size) }
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                _isProbingHarvested.value = false
            }
        }
    }

    fun clearHarvestedProbes() {
        harvestedProbeJob?.cancel()
        harvestedProbeJob = null
        _isProbingHarvested.value = false
        _harvestedSizes.value = emptyMap()
    }

    fun registerPendingArtwork(tabKey: String, media: GrabbedMedia) {
        val artwork = media.artworkUrl ?: mediaGrabber.latestArtworkForTab(tabKey)
        val extras = mediaGrabber.latestArtworksForTab(tabKey)
        val title = mediaGrabber.latestTitleForTab(tabKey) ?: media.title
        audioTagInjector.registerPendingArtwork(
            mediaUrl = media.url,
            artworkUrl = artwork,
            title = title,
            referer = media.referer,
            userAgent = media.userAgent,
            extraArtworkUrls = extras
        )
    }

    // --- Tab Thumbnails (0.25x RGB_565 in LruCache) ---
    fun captureTabThumbnail(tabKey: String, webView: WebView?) {
        val wv = webView ?: return
        val w = wv.width
        val h = wv.height
        if (w <= 0 || h <= 0) return
        val targetW = (w * 0.25f).toInt().coerceIn(80, 360)
        val targetH = (h * 0.25f).toInt().coerceIn(80, 640)
        runCatching {
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = Canvas(bitmap)
            canvas.scale(targetW.toFloat() / w.toFloat(), targetH.toFloat() / h.toFloat())
            wv.draw(canvas)
            thumbnailCache.put(tabKey, bitmap)
            _thumbnailVersion.value = _thumbnailVersion.value + 1
        }
    }

    fun getTabThumbnail(tabKey: String): Bitmap? = thumbnailCache.get(tabKey)

    fun removeTabThumbnail(tabKey: String) {
        thumbnailCache.remove(tabKey)
        _thumbnailVersion.value = _thumbnailVersion.value + 1
    }

    fun clearAllThumbnails() {
        thumbnailCache.evictAll()
        _thumbnailVersion.value = _thumbnailVersion.value + 1
    }

    // --- Favicon Loader & Bounded Disk/RAM Cache ---

    private fun cacheFavicon(host: String, bitmap: Bitmap) {
        val snapshot = synchronized(faviconCacheLock) {
            faviconCache.put(host, bitmap)
            faviconCache.snapshot()
        }
        _favicons.value = snapshot
    }

    private fun scaleFaviconIfNeeded(bitmap: Bitmap): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= MAX_FAVICON_DIM_PX) return bitmap
        val ratio = MAX_FAVICON_DIM_PX.toFloat() / largest.toFloat()
        val targetW = (bitmap.width * ratio).toInt().coerceAtLeast(16)
        val targetH = (bitmap.height * ratio).toInt().coerceAtLeast(16)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true).also { scaled ->
            if (scaled !== bitmap) bitmap.recycle()
        }
    }

    fun requestFavicon(urlOrHost: String) {
        val host = normalizeHost(urlOrHost)
        if (host.isBlank()) return
        val alreadyCached = synchronized(faviconCacheLock) { faviconCache.get(host) != null }
        if (alreadyCached) return
        if (!inFlightFavicons.add(host)) return

        viewModelScope.launch(dispatchers.io) {
            try {
                val diskFile = File(faviconDir, "${host.hashCode().toUInt().toString(16)}.png")
                if (diskFile.exists() && diskFile.length() > 0L) {
                    val cached = BitmapFactory.decodeFile(diskFile.absolutePath)
                    if (cached != null && cached.width > 0 && cached.height > 0) {
                        cacheFavicon(host, scaleFaviconIfNeeded(cached))
                        return@launch
                    }
                }

                val candidates = listOf(
                    "https://www.google.com/s2/favicons?domain=${Uri.encode(host)}&sz=128",
                    "https://$host/favicon.ico"
                )
                for (iconUrl in candidates) {
                    val downloaded = fetchBitmap(iconUrl) ?: continue
                    val sized = scaleFaviconIfNeeded(downloaded)
                    runCatching {
                        FileOutputStream(diskFile).use { out ->
                            sized.compress(Bitmap.CompressFormat.PNG, 90, out)
                        }
                    }
                    cacheFavicon(host, sized)
                    return@launch
                }
            } finally {
                inFlightFavicons.remove(host)
            }
        }
    }

    private fun fetchBitmap(url: String): Bitmap? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Android) TylosBrowser/2.0")
            .build()
        faviconHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val bytes = resp.body?.bytes() ?: return@use null
            if (bytes.isEmpty() || bytes.size > 512 * 1024) return@use null
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
            if (bmp.width >= 12 && bmp.height >= 12) bmp else null
        }
    }.getOrNull()

    // --- Safe Wallpaper Import & Resize inside filesDir ---

    fun importStartPageWallpaper(uri: Uri) {
        viewModelScope.launch(dispatchers.io) {
            val savedPath = runCatching {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, boundsOpts)
                }
                val rawW = boundsOpts.outWidth
                val rawH = boundsOpts.outHeight
                if (rawW <= 0 || rawH <= 0) return@runCatching null

                val maxTargetDim = 1440
                var sampleSize = 1
                while ((rawW / sampleSize) > maxTargetDim * 2 || (rawH / sampleSize) > maxTargetDim * 2) {
                    sampleSize *= 2
                }

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOpts)
                } ?: return@runCatching null

                val largest = max(decoded.width, decoded.height)
                val finalBitmap = if (largest > maxTargetDim) {
                    val ratio = maxTargetDim.toFloat() / largest.toFloat()
                    val scaledW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                    val scaledH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(decoded, scaledW, scaledH, true).also {
                        if (it !== decoded) decoded.recycle()
                    }
                } else {
                    decoded
                }

                context.filesDir.listFiles { f ->
                    f.name.startsWith("browser_wallpaper_") && f.name.endsWith(".jpg")
                }?.forEach { runCatching { it.delete() } }

                val outFile = File(context.filesDir, "browser_wallpaper_${System.currentTimeMillis()}.jpg")
                FileOutputStream(outFile).use { out ->
                    finalBitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                }
                finalBitmap.recycle()
                outFile.absolutePath
            }.getOrNull()

            if (savedPath != null) {
                settingsDataStore.setBrowserStartWallpaperPath(savedPath)
                settingsDataStore.setBrowserStartBgMode(StartBgMode.WALLPAPER.name)
                _statusMessage.value = context.getString(R.string.browser_wallpaper_saved)
            } else {
                _statusMessage.value = context.getString(R.string.browser_wallpaper_error)
            }
        }
    }
    fun clearStartPageWallpaper() {
        viewModelScope.launch(dispatchers.io) {
            context.filesDir.listFiles { f ->
                f.name.startsWith("browser_wallpaper_") && f.name.endsWith(".jpg")
            }?.forEach { runCatching { it.delete() } }
            settingsDataStore.setBrowserStartWallpaperPath(null)
            settingsDataStore.setBrowserStartBgMode(StartBgMode.GRADIENT.name)
        }
    }
    fun clearBrowsingData(
        clearCache: Boolean,
        clearCookies: Boolean,
        clearHistory: Boolean,
        activeWebViews: Collection<WebView>
    ) {
        if (!clearCache && !clearCookies && !clearHistory) return
        viewModelScope.launch {
            if (clearCache || clearCookies) {
                withContext(dispatchers.main) {
                    if (clearCache) {
                        activeWebViews.forEach { wv -> runCatching { wv.clearCache(true) } }
                    }
                    if (clearCookies) {
                        runCatching {
                            val cm = CookieManager.getInstance()
                            cm.removeAllCookies(null)
                            cm.flush()
                        }
                        runCatching { WebStorage.getInstance().deleteAllData() }
                    }
                }
            }
            if (clearHistory) {
                withContext(dispatchers.io) {
                    browserDao.clearHistory()
                }
            }
            _statusMessage.value = context.getString(R.string.browser_data_cleared)
        }
    }

    // --- Core Browser Settings Mutations ---

    fun setDefaultSearchEngine(engineId: String) = viewModelScope.launch {
        settingsDataStore.setDefaultSearchEngine(engineId)
    }

    fun setBarPosition(position: BrowserBarPosition) = viewModelScope.launch {
        settingsDataStore.setBrowserBarPosition(position.name)
    }

    fun setAdBlockLevel(level: AdBlockLevel) = viewModelScope.launch {
        settingsDataStore.setBrowserAdBlockLevel(level.name)
    }

    fun setBlockPopups(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserBlockPopups(enabled)
    }

    fun setForceDarkWeb(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserForceDarkWeb(enabled)
    }

    fun setForceHttps(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserForceHttps(enabled)
    }

    fun setJavaScriptEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserJavaScriptEnabled(enabled)
    }

    fun setDesktopDefault(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserDesktopDefault(enabled)
    }

    fun setTextZoomPercent(percent: Int) = viewModelScope.launch {
        settingsDataStore.setBrowserTextZoomPercent(percent)
    }

    fun setMediaNotificationEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserMediaNotificationEnabled(enabled)
        mediaController.setEnabled(enabled)
    }

    fun toggleSiteShieldAllowlist(host: String) = viewModelScope.launch {
        settingsDataStore.toggleBrowserShieldAllowlist(host)
    }

    // --- Start Page & Speed Dial Mutations ---

    fun updateLiveStartColorPreview(preview: StartColorPreview?) {
        _liveStartColorPreview.value = preview
    }

    fun preResolveSearchEngineHost(engine: BrowserSearchEngine) {
        val host = normalizeHost(engine.searchPrefix)
        if (host.isBlank()) return
        viewModelScope.launch(dispatchers.io) {
            runCatching { InetAddress.getByName(host) }
        }
    }

    fun setStartBgMode(mode: StartBgMode) = viewModelScope.launch {
        _liveStartColorPreview.value = null
        settingsDataStore.setBrowserStartBgMode(mode.name)
    }

    fun setStartGradientPreset(preset: StartGradientPreset) = viewModelScope.launch {
        _liveStartColorPreview.value = null
        settingsDataStore.setBrowserStartGradientId(preset.name)
        settingsDataStore.setBrowserStartBgMode(StartBgMode.GRADIENT.name)
    }

    fun setStartCustomColorHex(hex: String, targetMode: StartBgMode) = viewModelScope.launch {
        settingsDataStore.setBrowserStartCustomColorHex(hex)
        if (targetMode == StartBgMode.GRADIENT) {
            settingsDataStore.setBrowserStartGradientId(StartGradientPreset.CUSTOM.name)
        }
        settingsDataStore.setBrowserStartBgMode(targetMode.name)
        _liveStartColorPreview.value = null
    }

    fun setStartCustomGradientColors(topHex: String, bottomHex: String) = viewModelScope.launch {
        settingsDataStore.setBrowserStartCustomGradientColors(topHex, bottomHex)
        _liveStartColorPreview.value = null
    }

    fun setStartWallpaperDim(dim: Float) = viewModelScope.launch {
        settingsDataStore.setBrowserStartWallpaperDim(dim)
    }

    fun setStartWallpaperBlur(blur: Float) = viewModelScope.launch {
        settingsDataStore.setBrowserStartWallpaperBlur(blur)
    }

    fun setStartShowBrand(show: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserStartShowBrand(show)
    }

    fun setStartShowSearch(show: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserStartShowSearch(show)
    }

    fun setStartShowSpeedDial(show: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserStartShowSpeedDial(show)
    }

    fun setStartShowLiveTransfers(show: Boolean) = viewModelScope.launch {
        settingsDataStore.setBrowserStartShowLiveTransfers(show)
    }

    fun upsertSpeedDialItem(existingId: String?, title: String, rawUrl: String) {
        val cleanedUrl = rawUrl.trim().let {
            if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "https://$it"
        }
        val cleanedTitle = title.trim().ifBlank { normalizeHost(cleanedUrl).ifBlank { cleanedUrl } }
        viewModelScope.launch {
            val current = speedDialItems.value.toMutableList()
            if (existingId != null) {
                val idx = current.indexOfFirst { it.id == existingId }
                if (idx >= 0) {
                    current[idx] = current[idx].copy(title = cleanedTitle, url = cleanedUrl)
                } else {
                    current.add(SpeedDialItem(title = cleanedTitle, url = cleanedUrl))
                }
            } else {
                current.add(SpeedDialItem(title = cleanedTitle, url = cleanedUrl))
            }
            settingsDataStore.setBrowserSpeedDialJson(SpeedDialCodec.encode(current))
            requestFavicon(cleanedUrl)
        }
    }

    fun deleteSpeedDialItem(id: String) {
        viewModelScope.launch {
            val updated = speedDialItems.value.filterNot { it.id == id }
            settingsDataStore.setBrowserSpeedDialJson(SpeedDialCodec.encode(updated))
        }
    }

    fun pinMostVisitedToSpeedDial(site: MostVisitedSite) {
        viewModelScope.launch {
            val current = speedDialItems.value.toMutableList()
            val exists = current.any { normalizeHost(it.url) == site.host }
            if (exists) {
                _statusMessage.value = context.getString(R.string.browser_speed_dial_already_pinned)
                return@launch
            }
            current.add(SpeedDialItem(title = site.title, url = site.url))
            settingsDataStore.setBrowserSpeedDialJson(SpeedDialCodec.encode(current))
            requestFavicon(site.url)
            _statusMessage.value = context.getString(R.string.browser_speed_dial_pinned_toast)
        }
    }

    // --- Room Persistence (preserves existing BrowserDao contracts) ---

    suspend fun loadPersistedTabs(): List<BrowserTabEntity> = withContext(dispatchers.io) {
        browserDao.loadTabs()
    }

    fun persistBrowserTabs(tabs: List<BrowserTabEntity>) {
        viewModelScope.launch(dispatchers.io) {
            browserDao.replaceAllTabs(tabs)
        }
    }

    fun addBookmark(title: String, url: String) {
        if (url.isBlank() || url == "about:blank" || url == TYLOS_HOME_URL) return
        viewModelScope.launch(dispatchers.io) {
            browserDao.insertBookmark(
                BookmarkEntity(
                    title = title.ifBlank { url },
                    url = url,
                    createdAt = System.currentTimeMillis()
                )
            )
            _statusMessage.value = context.getString(R.string.browser_bookmark_saved)
        }
    }

    fun toggleBookmark(title: String, url: String) {
        if (url.isBlank() || url == "about:blank" || url == TYLOS_HOME_URL) return
        viewModelScope.launch(dispatchers.io) {
            if (browserDao.isBookmarked(url)) {
                browserDao.deleteBookmarkByUrl(url)
                _statusMessage.value = context.getString(R.string.browser_bookmark_removed)
            } else {
                browserDao.insertBookmark(
                    BookmarkEntity(
                        title = title.ifBlank { url },
                        url = url,
                        createdAt = System.currentTimeMillis()
                    )
                )
                _statusMessage.value = context.getString(R.string.browser_bookmark_saved)
            }
        }
    }

    fun deleteBookmark(id: Long) = viewModelScope.launch(dispatchers.io) {
        browserDao.deleteBookmark(id)
    }

    fun recordHistory(title: String, url: String, isPrivate: Boolean) {
        if (isPrivate || url.isBlank() || url == "about:blank" || url == TYLOS_HOME_URL) return
        viewModelScope.launch(dispatchers.io) {
            browserDao.insertHistory(
                BrowserHistoryEntity(
                    title = title.ifBlank { url },
                    url = url,
                    visitedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun clearBrowserHistory() = viewModelScope.launch(dispatchers.io) {
        browserDao.clearHistory()
        _statusMessage.value = context.getString(R.string.browser_history_cleared)
    }

    override fun onCleared() {
        unregisterRequestObserver(mediaGrabber)
        mediaController.stopAndClear(sendJsStop = false)
        mediaGrabber.clearAll()
        thumbnailCache.evictAll()
        synchronized(faviconCacheLock) {
            faviconCache.evictAll()
        }
        _favicons.value = emptyMap()
        super.onCleared()
    }

    private companion object {
        const val MAX_FAVICON_RAM_BYTES = 3 * 1024 * 1024
        const val MAX_FAVICON_DIM_PX = 128
    }
}

data class StartColorPreview(
    val mode: StartBgMode,
    val topHex: String,
    val bottomHex: String = ""
)
