package com.udm.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.annotation.StringRes
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.udm.R
import com.udm.capture.BatchParser
import com.udm.capture.CategoryIndex
import com.udm.capture.ClipboardObserver
import com.udm.capture.TxtFileImporter
import com.udm.common.*
import com.udm.data.*
import com.udm.designsystem.ThemeTokens
import com.udm.download.AddDownloadUseCase
import com.udm.download.ProgressAggregator
import com.udm.download.VerifyFileUseCase
import android.webkit.HttpAuthHandler
import com.udm.network.AppUpdateCheckResult
import com.udm.network.AppUpdateChecker
import com.udm.network.CapabilityProber
import com.udm.network.NetworkModule
import com.udm.network.NativeProxyController
import com.udm.network.ProxyTestResult
import com.udm.network.SiteProfileCodec
import com.udm.network.SiteProfileRecord
import com.udm.network.WebViewProxyBridge
import com.udm.network.WebViewProxyStatus
import com.udm.storage.*
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.Locale
import javax.inject.Inject
import com.udm.download.DataQuotaManager
import com.udm.download.SmartScheduleController
import com.udm.torrent.TorrentLiveMap
import com.udm.torrent.TorrentSessionManager
typealias TorrentTaskMap = Map<Long, TorrentTaskEntity>
enum class DownloadsTab {
    ALL, ACTIVE, QUEUED, PAUSED, COMPLETED, FAILED, RECOVERY
}
enum class DownloadsSortOrder {
    QUEUE_ORDER,
    NEWEST,
    LARGEST,
    NAME_ASC,
    OLDEST
}
data class DownloadsQueueStats(
    val activeCount: Int = 0,
    val queuedCount: Int = 0,
    val pausedCount: Int = 0,
    val scheduledWaitingCount: Int = 0,
    val userPausedCount: Int = 0
) {
    val activeOrQueuedCount: Int get() = activeCount + queuedCount
}
enum class FileSortOrder(@StringRes val labelRes: Int) {
    DATE_DESC(R.string.files_sort_date_desc),
    NAME_ASC(R.string.files_sort_name_asc),
    NAME_DESC(R.string.files_sort_name_desc),
    SIZE_DESC(R.string.files_sort_size_desc)
}

enum class AnalyticsTimeRange {
    TODAY,
    SEVEN_DAYS,
    THIRTY_DAYS,
    ALL
}

sealed interface ProxyTestUiState {
    data object Idle : ProxyTestUiState
    data object Testing : ProxyTestUiState
    data class Success(val latencyMs: Long) : ProxyTestUiState
    data class Error(val message: String) : ProxyTestUiState
}

sealed interface AppUpdateUiState {
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data class UpToDate(val currentVersion: String) : AppUpdateUiState
    data class Available(
        val latestVersion: String,
        val releaseNotes: String,
        val apkUrl: String?,
        val apkFileName: String,
        val apkSizeBytes: Long,
        val releasePageUrl: String
    ) : AppUpdateUiState
    data class Error(val message: String) : AppUpdateUiState
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TylosViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: DownloadRepository,
    private val downloadDao: DownloadDao,
    private val segmentDao: SegmentDao,
    private val analyticsDao: AnalyticsDao,
    private val themeProfileDao: ThemeProfileDao,
    private val browserDao: BrowserDao,
    private val settingsDataStore: SettingsDataStore,
    private val transientSecretStore: TransientSecretStore,
    private val nativeProxyController: NativeProxyController,
    private val webViewProxyBridge: WebViewProxyBridge,
    private val localeController: LocaleController,
    private val aggregator: ProgressAggregator,
    private val verifyFileUseCase: VerifyFileUseCase,
    private val dataExporter: DataExporter,
    private val dataImporter: DataImporter,
    private val stagingManager: StagingManager,
    private val treePersistence: ScopedTreePersistence,
    private val destinationValidator: DestinationValidator,
    private val addDownloadUseCase: AddDownloadUseCase,
    private val txtFileImporter: TxtFileImporter,
    private val clipboardObserver: ClipboardObserver,
    private val dataQuotaManager: DataQuotaManager,
    private val smartScheduleController: SmartScheduleController,
    private val floatingSpeedOverlayController: FloatingSpeedOverlayController,
    private val torrentDao: TorrentDao,
    private val torrentSessionManager: TorrentSessionManager,
    private val appUpdateChecker: AppUpdateChecker,
    private val dispatchers: AppDispatchers
) : ViewModel() {
    val settings: StateFlow<AppSettings> = settingsDataStore.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    val webViewProxyStatus: StateFlow<WebViewProxyStatus> = webViewProxyBridge.status
    private val _proxyTestState = MutableStateFlow<ProxyTestUiState>(ProxyTestUiState.Idle)
    val proxyTestState: StateFlow<ProxyTestUiState> = _proxyTestState.asStateFlow()
    private var proxyTestJob: Job? = null
    private companion object {
        const val UPDATE_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        const val SILENT_UPDATE_TIMEOUT_SEC = 8L
        const val SILENT_UPDATE_START_DELAY_MS = 1_200L
    }

    private val _appUpdateState = MutableStateFlow<AppUpdateUiState>(AppUpdateUiState.Idle)
    val appUpdateState: StateFlow<AppUpdateUiState> = _appUpdateState.asStateFlow()
    private val _updateBannerVersion = MutableStateFlow<String?>(null)
    val updateBannerVersion: StateFlow<String?> = _updateBannerVersion.asStateFlow()
    private var appUpdateJob: Job? = null
    private var silentUpdateCheckStarted = false

    fun checkForAppUpdateSilently() {
        if (silentUpdateCheckStarted) return
        silentUpdateCheckStarted = true
        viewModelScope.launch {
            val initialSettings = settingsDataStore.settings.first()
            val currentVersion = appUpdateChecker.currentVersionName()
            val pending = initialSettings.pendingUpdateVersion.trim()
            if (pending.isNotEmpty()) {
                if (AppUpdateChecker.isNewerVersion(pending, currentVersion) &&
                    !pending.equals(initialSettings.dismissedUpdateVersion, ignoreCase = true)
                ) {
                    _updateBannerVersion.value = pending
                } else {
                    settingsDataStore.setPendingUpdateVersion("")
                }
            }

            delay(SILENT_UPDATE_START_DELAY_MS)
            val currentSettings = settingsDataStore.settings.first()
            val now = System.currentTimeMillis()
            if (currentSettings.lastUpdateCheckAtMs > 0L &&
                now - currentSettings.lastUpdateCheckAtMs < UPDATE_CHECK_INTERVAL_MS
            ) {
                return@launch
            }
            when (val result = appUpdateChecker.checkLatestRelease(timeoutSeconds = SILENT_UPDATE_TIMEOUT_SEC)) {
                is AppUpdateCheckResult.UpToDate -> {
                    settingsDataStore.setLastUpdateCheckAt(now)
                    settingsDataStore.setPendingUpdateVersion("")
                    _updateBannerVersion.value = null
                }
                is AppUpdateCheckResult.UpdateAvailable -> {
                    settingsDataStore.setLastUpdateCheckAt(now)
                    if (_appUpdateState.value is AppUpdateUiState.Idle) {
                        _appUpdateState.value = AppUpdateUiState.Available(
                            latestVersion = result.latestVersion,
                            releaseNotes = result.releaseNotes,
                            apkUrl = result.apkUrl,
                            apkFileName = result.apkFileName,
                            apkSizeBytes = result.apkSizeBytes,
                            releasePageUrl = result.releasePageUrl
                        )
                    }
                    val latestDismissed = settingsDataStore.settings.first().dismissedUpdateVersion
                    if (!result.latestVersion.equals(latestDismissed, ignoreCase = true)) {
                        settingsDataStore.setPendingUpdateVersion(result.latestVersion)
                        _updateBannerVersion.value = result.latestVersion
                    } else {
                        settingsDataStore.setPendingUpdateVersion("")
                    }
                }
                AppUpdateCheckResult.NotConfigured,
                is AppUpdateCheckResult.Failed -> Unit
            }
        }
    }

    fun dismissUpdateBanner(version: String) {
        _updateBannerVersion.value = null
        viewModelScope.launch(dispatchers.io) {
            settingsDataStore.setDismissedUpdateVersion(version)
            settingsDataStore.setPendingUpdateVersion("")
        }
    }

    fun onUpdateBannerOpened(version: String) {
        dismissUpdateBanner(version)
        if (_appUpdateState.value is AppUpdateUiState.Idle || _appUpdateState.value is AppUpdateUiState.Error) {
            checkForAppUpdate()
        }
    }

    fun checkForAppUpdate() {
        appUpdateJob?.cancel()
        _appUpdateState.value = AppUpdateUiState.Checking
        appUpdateJob = viewModelScope.launch {
            when (val result = appUpdateChecker.checkLatestRelease()) {
                is AppUpdateCheckResult.UpToDate -> {
                    settingsDataStore.setLastUpdateCheckAt(System.currentTimeMillis())
                    settingsDataStore.setPendingUpdateVersion("")
                    _updateBannerVersion.value = null
                    _appUpdateState.value = AppUpdateUiState.UpToDate(result.currentVersion)
                }
                is AppUpdateCheckResult.UpdateAvailable -> {
                    settingsDataStore.setLastUpdateCheckAt(System.currentTimeMillis())
                    _updateBannerVersion.value = null
                    settingsDataStore.setPendingUpdateVersion("")
                    settingsDataStore.setDismissedUpdateVersion(result.latestVersion)
                    _appUpdateState.value = AppUpdateUiState.Available(
                        latestVersion = result.latestVersion,
                        releaseNotes = result.releaseNotes,
                        apkUrl = result.apkUrl,
                        apkFileName = result.apkFileName,
                        apkSizeBytes = result.apkSizeBytes,
                        releasePageUrl = result.releasePageUrl
                    )
                }
                AppUpdateCheckResult.NotConfigured -> {
                    _appUpdateState.value = AppUpdateUiState.Error(
                        context.getString(R.string.update_repo_not_configured)
                    )
                }
                is AppUpdateCheckResult.Failed -> {
                    _appUpdateState.value = AppUpdateUiState.Error(
                        context.getString(R.string.update_check_failed, result.message)
                    )
                }
            }
        }
    }

    fun downloadAppUpdate(apkUrl: String, fileName: String) {
        enqueueDownload(
            rawUrl = apkUrl,
            customFileName = fileName,
            enqueueMode = EnqueueMode.START_NOW,
            forceManualStart = true
        )
        _statusBanner.value = context.getString(R.string.update_download_started)
    }
    fun handleWebViewProxyAuth(host: String?, realm: String?, handler: HttpAuthHandler?): Boolean =

        webViewProxyBridge.handleHttpAuthRequest(host, realm, handler)

    val savedThemes: StateFlow<List<ThemeProfileEntity>> = themeProfileDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val activeThemeTokens: StateFlow<ThemeTokens> = combine(settings, savedThemes) { s, list ->
        val baseTokens = ThemeTokens.findBuiltIn(s.activeThemeId)
            ?: list.firstOrNull { it.id == s.activeThemeId }?.let { ThemeTokens.fromJson(it.tokensJson) }
            ?: ThemeTokens.DefaultLight
        baseTokens.copy(
            density = s.layoutDensity,
            animationLevel = s.animationLevel,
            cornerStyle = s.cornerStyle,
            progressStyle = s.progressStyle,
            fontScale = s.fontScale,
            usePersianFont = s.usePersianFont
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemeTokens.DefaultLight)

    private val statusOrderComparator = compareBy<DownloadEntity> { it.queueOrder }
        .thenBy { it.createdAt }
    private val recoveryOrderComparator = compareBy<DownloadEntity> {
        if (it.status == DownloadStatus.FAILED) 0 else 1
    }.thenByDescending { it.finishedAt ?: Long.MIN_VALUE }
        .thenByDescending { it.createdAt }

    val allDownloads: StateFlow<List<DownloadEntity>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeDownloads: StateFlow<List<DownloadEntity>> = allDownloads
        .map { list ->
            list.filter {
                it.status == DownloadStatus.ACTIVE ||
                        it.status == DownloadStatus.VERIFYING ||
                        it.status == DownloadStatus.PUBLISHING
            }.sortedWith(statusOrderComparator)
        }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val queuedDownloads: StateFlow<List<DownloadEntity>> = allDownloads
        .map { list ->
            list.filter { it.status == DownloadStatus.QUEUED }
                .sortedWith(statusOrderComparator)
        }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val pausedDownloads: StateFlow<List<DownloadEntity>> = allDownloads
        .map { list ->
            list.filter { it.status == DownloadStatus.PAUSED }
                .sortedWith(statusOrderComparator)
        }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val completedDownloads: StateFlow<List<DownloadEntity>> = allDownloads
        .map { list ->
            list.filter { it.status == DownloadStatus.COMPLETED }
                .sortedWith(statusOrderComparator)
        }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val failedDownloads: StateFlow<List<DownloadEntity>> = allDownloads
        .map { list ->
            list.filter {
                it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELLED
            }.sortedWith(statusOrderComparator)
        }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recoveryDownloads: StateFlow<List<DownloadEntity>> = allDownloads
        .map { list ->
            list.filter {
                it.status == DownloadStatus.FAILED ||
                        (it.status == DownloadStatus.PAUSED && (
                                it.pauseReason == PauseReason.SYSTEM ||
                                        it.pauseReason == PauseReason.PREEMPTED ||
                                        it.pauseReason == PauseReason.NETWORK ||
                                        it.pauseReason == PauseReason.BATTERY
                                ))
            }.sortedWith(recoveryOrderComparator)
        }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val distinctCategoryGroups: StateFlow<List<CategoryIndex.Group>> = allDownloads
        .map { list ->
            val cats = list.asSequence()
                .filter { it.status != DownloadStatus.CANCELLED }
                .map { it.category }
                .distinct()
                .toList()
            CategoryIndex.activeGroups(cats)
        }
        .distinctUntilChanged()
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), listOf(CategoryIndex.Group.ALL))

    val downloadsQueueStats: StateFlow<DownloadsQueueStats> = allDownloads
        .map { list ->
            var active = 0
            var queued = 0
            var paused = 0
            var scheduledWaiting = 0
            var userPaused = 0
            for (item in list) {
                when (item.status) {
                    DownloadStatus.ACTIVE,
                    DownloadStatus.VERIFYING,
                    DownloadStatus.PUBLISHING -> active++
                    DownloadStatus.QUEUED -> queued++
                    DownloadStatus.PAUSED -> {
                        paused++
                        if (item.pauseReason == PauseReason.SCHEDULE_WINDOW) {
                            scheduledWaiting++
                        } else {
                            userPaused++
                        }
                    }
                    else -> Unit
                }
            }
            DownloadsQueueStats(
                activeCount = active,
                queuedCount = queued,
                pausedCount = paused,
                scheduledWaitingCount = scheduledWaiting,
                userPausedCount = userPaused
            )
        }
        .distinctUntilChanged()
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DownloadsQueueStats())

    // File Manager state
    private val _fileCategoryGroup = MutableStateFlow(CategoryIndex.Group.ALL)
    val fileCategoryGroup: StateFlow<CategoryIndex.Group> = _fileCategoryGroup.asStateFlow()

    private val _fileSortOrder = MutableStateFlow(FileSortOrder.DATE_DESC)
    val fileSortOrder: StateFlow<FileSortOrder> = _fileSortOrder.asStateFlow()

    val availableFileGroups: StateFlow<List<CategoryIndex.Group>> = completedDownloads
        .map { list -> CategoryIndex.activeGroups(list.map { it.category }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), listOf(CategoryIndex.Group.ALL))

    val managedFiles: StateFlow<List<DownloadEntity>> = combine(_fileCategoryGroup, _fileSortOrder) { g, s -> g to s }
        .flatMapLatest { (group, sort) ->
            repository.observeCompletedFiltered(group.toDbCategory(), sort.name)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val showSafOnboardingBanner: StateFlow<Boolean> = settings
        .map { Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !it.safOnboardingDone && it.defaultDestinationTreeUri == null }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val clipboardSuggestion: StateFlow<ClipboardObserver.Suggestion?> = clipboardObserver.suggestion
    val liveSpeeds = aggregator.liveSpeeds
    val liveBytes = aggregator.liveBytes
    val publishingProgress = aggregator.publishingProgress
    val quotaUsage: StateFlow<DataQuotaManager.UsageSnapshot> = dataQuotaManager.usage
    val torrentTasks: StateFlow<TorrentTaskMap> = torrentDao.observeAll()
        .map { list -> list.associateBy { it.downloadId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val torrentLiveStates: StateFlow<TorrentLiveMap> = torrentSessionManager.liveStates
    // Analytics & Speed Chart
    val totalCompletedBytes: StateFlow<Long> = downloadDao.observeTotalCompletedBytes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val completedCount: StateFlow<Int> = downloadDao.observeCompletedCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val failedCount: StateFlow<Int> = downloadDao.observeFailedCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val peakSpeed: StateFlow<Long> = analyticsDao.observeOverallPeakSpeed()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val avgSpeed: StateFlow<Long> = analyticsDao.observeOverallAverageSpeed()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)
    val networkUsage: StateFlow<List<NetworkUsageRow>> = analyticsDao.observeBytesByNetworkType()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _analyticsTimeRange = MutableStateFlow(AnalyticsTimeRange.ALL)
    val analyticsTimeRange: StateFlow<AnalyticsTimeRange> = _analyticsTimeRange.asStateFlow()

    private val _analyticsRefreshTick = MutableStateFlow(0L)

    private val analyticsSinceMs: Flow<Long> = combine(
        _analyticsTimeRange,
        settings.map { it.analyticsResetAtMs }.distinctUntilChanged(),
        _analyticsRefreshTick
    ) { range, resetAt, _ ->
        val rangeStart = when (range) {
            AnalyticsTimeRange.TODAY -> Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            AnalyticsTimeRange.SEVEN_DAYS -> System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
            AnalyticsTimeRange.THIRTY_DAYS -> System.currentTimeMillis() - 30L * 24L * 60L * 60L * 1000L
            AnalyticsTimeRange.ALL -> 0L
        }
        maxOf(rangeStart, resetAt)
    }.distinctUntilChanged()

    val analyticsTotalBytes: StateFlow<Long> = analyticsSinceMs
        .flatMapLatest { since -> downloadDao.observeTotalCompletedBytesSince(since) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val analyticsCompletedCount: StateFlow<Int> = analyticsSinceMs
        .flatMapLatest { since -> downloadDao.observeCompletedCountSince(since) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val analyticsFailedCount: StateFlow<Int> = analyticsSinceMs
        .flatMapLatest { since -> downloadDao.observeFailedCountSince(since) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val analyticsPeakSpeed: StateFlow<Long> = analyticsSinceMs
        .flatMapLatest { since -> analyticsDao.observePeakSpeedSince(since) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val analyticsAvgSpeed: StateFlow<Long> = analyticsSinceMs
        .flatMapLatest { since -> analyticsDao.observeAverageSpeedSince(since) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val analyticsNetworkUsage: StateFlow<List<NetworkUsageRow>> = analyticsSinceMs
        .flatMapLatest { since -> analyticsDao.observeBytesByNetworkTypeSince(since) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun selectAnalyticsTimeRange(range: AnalyticsTimeRange) {
        _analyticsTimeRange.value = range
    }

    fun resetAnalyticsStats() {
        viewModelScope.launch(dispatchers.io) {
            analyticsDao.clearAllSamples()
            settingsDataStore.setAnalyticsResetAt(System.currentTimeMillis())
            _analyticsRefreshTick.value = System.currentTimeMillis()
            _statusBanner.value = context.getString(R.string.analytics_reset_done)
        }
    }

    private val _selectedChartDownloadId = MutableStateFlow<Long?>(null)
    val selectedChartDownloadId: StateFlow<Long?> = _selectedChartDownloadId.asStateFlow()

    val effectiveChartDownloadId: StateFlow<Long?> =
        combine(_selectedChartDownloadId, activeDownloads, allDownloads) { selected, active, all ->
            when {
                selected != null && all.any { it.id == selected } -> selected
                active.isNotEmpty() -> active.first().id
                all.isNotEmpty() -> all.first().id
                else -> null
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val chartSpeedSamples: StateFlow<List<SpeedSampleEntity>> =
        combine(effectiveChartDownloadId, _analyticsRefreshTick) { id, _ -> id }
            .flatMapLatest { id ->
                if (id == null) {
                    flowOf(emptyList())
                } else {
                    liveSpeeds
                        .transform {
                        val samples = withContext(dispatchers.io) {
                                val secondSamples = analyticsDao.speedHistory(
                                    downloadId = id,
                                    granularity = SampleGranularity.SECOND,
                                    limit = AnalyticsDao.MAX_CHART_POINTS
                                )
                                if (secondSamples.size >= 2) {
                                    secondSamples
                                } else {
                                    val minuteSamples = analyticsDao.speedHistory(
                                        downloadId = id,
                                        granularity = SampleGranularity.MINUTE,
                                        limit = AnalyticsDao.MAX_CHART_POINTS
                                    )
                                    if (minuteSamples.size >= 2) minuteSamples else secondSamples
                                }
                            }
                            emit(samples)
                            delay(1_000L)
                        }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val pagedEvents: Flow<PagingData<DownloadEventLogEntity>> = Pager(
        config = PagingConfig(
            pageSize = 30,
            prefetchDistance = 10,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { analyticsDao.pagedEventLog() }
    ).flow.cachedIn(viewModelScope)

    val recentEvents: StateFlow<List<DownloadEventLogEntity>> = analyticsDao.observeRecentEvents(200)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val bookmarks: StateFlow<List<BookmarkEntity>> = browserDao.observeBookmarks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val browserHistory: StateFlow<List<BrowserHistoryEntity>> = browserDao.observeHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _selectedDownloadsTab = MutableStateFlow(DownloadsTab.ALL)
    val selectedDownloadsTab: StateFlow<DownloadsTab> = _selectedDownloadsTab.asStateFlow()

    private val _selectedCategoryGroup = MutableStateFlow(CategoryIndex.Group.ALL)
    val selectedCategoryGroup: StateFlow<CategoryIndex.Group> = _selectedCategoryGroup.asStateFlow()

    private val _downloadsSearchQuery = MutableStateFlow("")
    val downloadsSearchQuery: StateFlow<String> = _downloadsSearchQuery.asStateFlow()

    private val _downloadsSortOrder = MutableStateFlow(DownloadsSortOrder.NEWEST)
    val downloadsSortOrder: StateFlow<DownloadsSortOrder> = _downloadsSortOrder.asStateFlow()

    private val _downloadsTorrentsOnly = MutableStateFlow(false)
    val downloadsTorrentsOnly: StateFlow<Boolean> = _downloadsTorrentsOnly.asStateFlow()

    private data class DownloadsFilterCriteria(
        val tab: DownloadsTab,
        val category: CategoryIndex.Group,
        val torrentsOnly: Boolean,
        val searchQuery: String,
        val sortOrder: DownloadsSortOrder
    )

    private val downloadsFilterCriteria: Flow<DownloadsFilterCriteria> = combine(
        _selectedDownloadsTab,
        _selectedCategoryGroup,
        _downloadsTorrentsOnly,
        _downloadsSearchQuery,
        _downloadsSortOrder
    ) { tab, category, torrentsOnly, query, sortOrder ->
        DownloadsFilterCriteria(tab, category, torrentsOnly, query, sortOrder)
    }

    val displayedDownloads: StateFlow<List<DownloadEntity>> = combine(
        allDownloads,
        torrentTasks,
        downloadsFilterCriteria
    ) { all, tTasks, criteria ->
        var list = when (criteria.tab) {
            DownloadsTab.ALL -> all
            DownloadsTab.ACTIVE -> all.filter {
                it.status == DownloadStatus.ACTIVE ||
                        it.status == DownloadStatus.VERIFYING ||
                        it.status == DownloadStatus.PUBLISHING
            }
            DownloadsTab.QUEUED -> all.filter { it.status == DownloadStatus.QUEUED }
            DownloadsTab.PAUSED -> all.filter { it.status == DownloadStatus.PAUSED }
            DownloadsTab.COMPLETED -> all.filter { it.status == DownloadStatus.COMPLETED }
            DownloadsTab.FAILED -> all.filter {
                it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELLED
            }
            DownloadsTab.RECOVERY -> all.filter {
                it.status == DownloadStatus.FAILED ||
                        (it.status == DownloadStatus.PAUSED && (
                                it.pauseReason == PauseReason.SYSTEM ||
                                        it.pauseReason == PauseReason.PREEMPTED ||
                                        it.pauseReason == PauseReason.NETWORK ||
                                        it.pauseReason == PauseReason.BATTERY
                                ))
            }
        }
        if (criteria.tab != DownloadsTab.RECOVERY && criteria.category != CategoryIndex.Group.ALL) {
            list = list.filter { CategoryIndex.groupOf(it.category) == criteria.category }
        }
        if (criteria.tab != DownloadsTab.RECOVERY && criteria.torrentsOnly && tTasks.isNotEmpty()) {
            list = list.filter { it.id in tTasks }
        }
        val q = criteria.searchQuery.trim()
        if (q.isNotEmpty()) {
            list = list.filter {
                it.fileName.contains(q, ignoreCase = true) ||
                        it.host.contains(q, ignoreCase = true)
            }
        }
        when (criteria.sortOrder) {
            DownloadsSortOrder.QUEUE_ORDER -> list.sortedWith(
                compareBy<DownloadEntity> { queueOrderBucket(it.status) }
                    .thenBy { it.queueOrder }
                    .thenBy { it.createdAt }
            )
            DownloadsSortOrder.NEWEST -> list.sortedByDescending { it.createdAt }
            DownloadsSortOrder.OLDEST -> list.sortedBy { it.createdAt }
            DownloadsSortOrder.LARGEST -> list.sortedByDescending { it.totalBytes ?: it.downloadedBytes }
            DownloadsSortOrder.NAME_ASC -> NaturalFileNameSort.sorted(list) { it.fileName }
        }
    }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _pendingBrowserUrl = MutableStateFlow<String?>(null)
    val pendingBrowserUrl: StateFlow<String?> = _pendingBrowserUrl.asStateFlow()

    private val _refreshTargetDownloadId = MutableStateFlow<Long?>(null)
    val refreshTargetDownloadId: StateFlow<Long?> = _refreshTargetDownloadId.asStateFlow()

    fun selectDownloadsTab(tab: DownloadsTab) {
        _selectedDownloadsTab.value = tab
    }

    fun selectCategoryGroup(group: CategoryIndex.Group) {
        _selectedCategoryGroup.value = group
    }

    fun setDownloadsSearchQuery(query: String) {
        _downloadsSearchQuery.value = query
    }

    fun setDownloadsSortOrder(order: DownloadsSortOrder) {
        _downloadsSortOrder.value = order
    }

    fun setDownloadsTorrentsOnly(enabled: Boolean) {
        _downloadsTorrentsOnly.value = enabled
    }
    private val queueReorderMutex = Mutex()

    private fun queueOrderBucket(status: DownloadStatus): Int = when (status) {
        DownloadStatus.ACTIVE, DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING -> 0
        DownloadStatus.QUEUED, DownloadStatus.PAUSED, DownloadStatus.FAILED -> 1
        DownloadStatus.COMPLETED, DownloadStatus.CANCELLED -> 2
    }

    fun moveDownloadsInQueue(selectedIds: Set<Long>, moveUp: Boolean) {
        if (selectedIds.isEmpty()) return
        viewModelScope.launch {
            queueReorderMutex.withLock {
                val currentDisplayed = displayedDownloads.value
                val currentAll = allDownloads.value
                val visibleQueueIds = currentDisplayed
                    .filter {
                        it.status == DownloadStatus.QUEUED ||
                                it.status == DownloadStatus.PAUSED ||
                                it.status == DownloadStatus.FAILED
                    }
                    .map { it.id }
                    .toMutableList()
                if (visibleQueueIds.size < 2) return@withLock

                val selectedInVisible = selectedIds.intersect(visibleQueueIds.toSet())
                if (selectedInVisible.isEmpty()) return@withLock

                val originalVisible = visibleQueueIds.toList()
                var changed = false
                if (moveUp) {
                    for (i in 1 until visibleQueueIds.size) {
                        if (visibleQueueIds[i] in selectedInVisible && visibleQueueIds[i - 1] !in selectedInVisible) {
                            val tmp = visibleQueueIds[i - 1]
                            visibleQueueIds[i - 1] = visibleQueueIds[i]
                            visibleQueueIds[i] = tmp
                            changed = true
                        }
                    }
                } else {
                    for (i in visibleQueueIds.lastIndex - 1 downTo 0) {
                        if (visibleQueueIds[i] in selectedInVisible && visibleQueueIds[i + 1] !in selectedInVisible) {
                            val tmp = visibleQueueIds[i + 1]
                            visibleQueueIds[i + 1] = visibleQueueIds[i]
                            visibleQueueIds[i] = tmp
                            changed = true
                        }
                    }
                }

                val wasAlreadyQueueSort = _downloadsSortOrder.value == DownloadsSortOrder.QUEUE_ORDER
                if (!changed && wasAlreadyQueueSort) return@withLock

                val hiddenQueueIds = currentAll
                    .filter {
                        (it.status == DownloadStatus.QUEUED ||
                                it.status == DownloadStatus.PAUSED ||
                                it.status == DownloadStatus.FAILED) &&
                                it.id !in originalVisible
                    }
                    .sortedWith(compareBy<DownloadEntity> { it.queueOrder }.thenBy { it.createdAt })
                    .map { it.id }
                val fullOrderedIds = visibleQueueIds + hiddenQueueIds
                withContext(dispatchers.io) {
                    downloadDao.applyQueueOrders(fullOrderedIds, baseOrder = 1L)
                }
                if (!wasAlreadyQueueSort) {
                    _downloadsSortOrder.value = DownloadsSortOrder.QUEUE_ORDER
                }
            }
        }
    }

    fun moveDownloadsToQueueEdge(selectedIds: Set<Long>, toFirst: Boolean) {
        if (selectedIds.isEmpty()) return
        viewModelScope.launch {
            queueReorderMutex.withLock {
                val currentDisplayed = displayedDownloads.value
                val currentAll = allDownloads.value
                val visibleQueueIds = currentDisplayed
                    .filter {
                        it.status == DownloadStatus.QUEUED ||
                                it.status == DownloadStatus.PAUSED ||
                                it.status == DownloadStatus.FAILED
                    }
                    .map { it.id }
                if (visibleQueueIds.size < 2) return@withLock

                val selectedInVisible = selectedIds.intersect(visibleQueueIds.toSet())
                if (selectedInVisible.isEmpty()) return@withLock

                val selectedOrdered = visibleQueueIds.filter { it in selectedInVisible }
                val unselectedOrdered = visibleQueueIds.filter { it !in selectedInVisible }
                val reorderedVisible = if (toFirst) {
                    selectedOrdered + unselectedOrdered
                } else {
                    unselectedOrdered + selectedOrdered
                }

                val hiddenQueueIds = currentAll
                    .filter {
                        (it.status == DownloadStatus.QUEUED ||
                                it.status == DownloadStatus.PAUSED ||
                                it.status == DownloadStatus.FAILED) &&
                                it.id !in visibleQueueIds
                    }
                    .sortedWith(compareBy<DownloadEntity> { it.queueOrder }.thenBy { it.createdAt })
                    .map { it.id }

                val wasAlreadyQueueSort = _downloadsSortOrder.value == DownloadsSortOrder.QUEUE_ORDER
                val changed = reorderedVisible != visibleQueueIds || (!toFirst && hiddenQueueIds.isNotEmpty())
                if (!changed && wasAlreadyQueueSort) return@withLock

                val fullOrderedIds = if (toFirst) {
                    selectedOrdered + unselectedOrdered + hiddenQueueIds
                } else {
                    unselectedOrdered + hiddenQueueIds + selectedOrdered
                }
                withContext(dispatchers.io) {
                    downloadDao.applyQueueOrders(fullOrderedIds, baseOrder = 1L)
                }
                if (!wasAlreadyQueueSort) {
                    _downloadsSortOrder.value = DownloadsSortOrder.QUEUE_ORDER
                }
            }
        }
    }

    fun resetDownloadsFilters() {
        _selectedDownloadsTab.value = DownloadsTab.ALL
        _selectedCategoryGroup.value = CategoryIndex.Group.ALL
        _downloadsTorrentsOnly.value = false
        _downloadsSortOrder.value = DownloadsSortOrder.NEWEST
    }


    fun selectFileCategoryGroup(group: CategoryIndex.Group) {
        _fileCategoryGroup.value = group
    }

    fun selectFileSortOrder(sort: FileSortOrder) {
        _fileSortOrder.value = sort
    }

    fun selectChartDownload(downloadId: Long?) {
        _selectedChartDownloadId.value = downloadId
    }

    fun clearEventLog() {
        viewModelScope.launch(dispatchers.io) {
            analyticsDao.clearAllEvents()
            _statusBanner.value = context.getString(R.string.analytics_log_cleared)
        }
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun showBanner(message: String) {
        _statusBanner.value = message
    }

    fun observeSegments(downloadId: Long): Flow<List<DownloadSegmentEntity>> =
        segmentDao.observeForDownload(downloadId)
    fun renameDownloadIfEditable(downloadId: Long, rawName: String) {
        val safeName = FileNameSanitizer.sanitize(rawName).takeIf { it.isNotBlank() } ?: return
        viewModelScope.launch(dispatchers.io) {
            if (downloadDao.updateFileName(downloadId, safeName) > 0) {
                _statusBanner.value = context.getString(R.string.download_details_name_saved)
            }
        }
    }
    fun updateDownloadPriorityIfEditable(downloadId: Long, priority: DownloadPriority) {
        viewModelScope.launch(dispatchers.io) { downloadDao.updatePriorityIfEditable(downloadId, priority) }
    }

    fun updateDownloadConnectionsIfEditable(downloadId: Long, count: Int) {
        val bounded = count.coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST)
        viewModelScope.launch(dispatchers.io) { downloadDao.updateConnectionsIfEditable(downloadId, bounded) }
    }

    fun updateDownloadSpeedLimitIfEditable(downloadId: Long, kbps: Long) {
        val bytesPerSecond = kbps.coerceAtLeast(0L) * 1024L
        viewModelScope.launch(dispatchers.io) { downloadDao.updateSpeedLimitIfEditable(downloadId, bytesPerSecond) }
    }
    fun updateDownloadSourceUrlIfEditable(downloadId: Long, rawUrl: String) {
        val trimmed = rawUrl.trim()
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (uri == null || scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
            _statusBanner.value = context.getString(R.string.error_invalid_url)
            return
        }
        val (host, path) = CapabilityProber.parseHostAndPath(trimmed)
        viewModelScope.launch(dispatchers.io) {
            val existing = downloadDao.getById(downloadId) ?: return@launch
            if (scheme == "http" && !existing.allowInsecureHttp) {
                _statusBanner.value = context.getString(R.string.download_details_http_not_allowed)
                return@launch
            }
            if (downloadDao.updateSourceUrlIfEditable(downloadId, trimmed, host, path) > 0) {
                _statusBanner.value = context.getString(R.string.download_details_url_updated)
            }
        }
    }
    fun dismissClipboardSuggestion() = clipboardObserver.dismissCurrent()

    fun readClipboardUrlOnUserTap(): String? = clipboardObserver.readUrlOnUserTap()

    fun readClipboardUrlForSearchOverlay(): String? = clipboardObserver.readUrlForSearchOverlay()

    fun readClipboardTextOnUserTap(): String? = clipboardObserver.readTextOnUserTap()

    suspend fun importTxtFromUri(uri: Uri): BatchParser.Result = txtFileImporter.load(uri)
    fun requestOpenInBrowser(url: String, refreshDownloadId: Long? = null) {
        _refreshTargetDownloadId.value = refreshDownloadId
        _pendingBrowserUrl.value = url
    }

    fun consumePendingBrowserUrl() {
        _pendingBrowserUrl.value = null
    }

    fun cancelBrowserRefreshMode() {
        _refreshTargetDownloadId.value = null
    }

    suspend fun checkPreProbeDuplicates(rawUrl: String): List<DownloadEntity> {
        val (host, path) = CapabilityProber.parseHostAndPath(rawUrl)
        if (host.isBlank()) return emptyList()
        return repository.findPreProbeDuplicates(host, path)
    }

    fun inferInitialFileName(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return ""
        val currentSettings = settings.value

        val inferred = SmartAutoRenamer.inferFromUrl(
            rawUrl = trimmed,
            extractUrlParams = currentSettings.autoRenameExtractUrlParams
        ) ?: runCatching { URLUtil.guessFileName(trimmed, null, null) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && it != "downloadfile.bin" }
            ?.let { SmartAutoRenamer.repairName(it, trimmed) }
        ?: return ""

        val category = CapabilityProber.classifyCategory(inferred, null)
        return if (currentSettings.autoRenameEnabled) {
            SmartAutoRenamer.applyPattern(
                originalFileName = inferred,
                sourceUrl = trimmed,
                pattern = currentSettings.autoRenamePattern,
                sequenceNumber = currentSettings.autoRenameCounter,
                calendarSystem = currentSettings.calendarSystem,
                category = category,
                locale = ContextLocale.of(context)
            )
        } else {
            inferred
        }
    }

    fun previewAutoRenamePattern(pattern: String): String {
        val currentSettings = settings.value
        return SmartAutoRenamer.applyPattern(
            originalFileName = "sample_video.mp4",
            sourceUrl = "https://cdn.example.com/files/sample_video.mp4",
            pattern = pattern,
            sequenceNumber = currentSettings.autoRenameCounter,
            calendarSystem = currentSettings.calendarSystem,
            category = FileCategory.VIDEO,
            locale = ContextLocale.of(context)
        )
    }
    fun enqueueDownload(
        rawUrl: String,
        customFileName: String? = null,
        connections: Int = settings.value.defaultConnectionsPerDownload,
        speedLimitKbps: Long = 0L,
        expectedSha256: String? = null,
        allowInsecureHttp: Boolean = settings.value.allowInsecureHttp,
        destinationTreeUri: String? = settings.value.defaultDestinationTreeUri,
        scheduledAt: Long? = null,
        scheduleMode: ScheduleMode = ScheduleMode.AUTO_CONSTRAINED,
        userAgent: String? = null,
        referer: String? = null,
        originHost: String? = null,
        cookie: String? = null,
        isPrivate: Boolean = false,
        enqueueMode: EnqueueMode = EnqueueMode.START_NOW,
        forceManualStart: Boolean = false,
        proxyMode: PerLinkProxyMode = PerLinkProxyMode.DEFAULT,
        proxyHost: String? = null,
        proxyPort: Int = 0,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        originPageUrl: String? = null,
        onEnqueued: (() -> Unit)? = null
    ) {
        val trimmed = rawUrl.trim()
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            _statusBanner.value = context.getString(R.string.error_invalid_url)
            onEnqueued?.invoke()
            return
        }

        val cleanOriginPageUrl = originPageUrl?.trim()?.takeIf { it.isNotBlank() }
        val refreshId = _refreshTargetDownloadId.value
        if (refreshId != null) {
            _refreshTargetDownloadId.value = null
            viewModelScope.launch(dispatchers.io) {
                addDownloadUseCase.refreshExpiredDownload(
                    downloadId = refreshId,
                    request = AddDownloadUseCase.Request(
                        url = trimmed,
                        suggestedName = customFileName?.takeIf { it.isNotBlank() }?.let { FileNameSanitizer.sanitize(it) },
                        allowInsecureHttp = allowInsecureHttp,
                        destinationTreeUri = destinationTreeUri,
                        userAgent = userAgent,
                        referer = referer,
                        cookieHeader = cookie,
                        isPrivate = isPrivate,
                        originPageUrl = cleanOriginPageUrl
                    )
                )
                _statusBanner.value = context.getString(R.string.browser_refresh_captured)
                if (onEnqueued != null) {
                    withContext(dispatchers.main) { onEnqueued() }
                }
            }
            return
        }
        viewModelScope.launch(dispatchers.io) {
            val (host, path) = CapabilityProber.parseHostAndPath(trimmed)
            val currentSettings = settingsDataStore.settings.first()
            val hasExplicitCustomName = !customFileName.isNullOrBlank()
            val baseName = if (hasExplicitCustomName) {
                FileNameSanitizer.sanitize(customFileName!!)
            } else {
                SmartAutoRenamer.inferFromUrl(
                    rawUrl = trimmed,
                    extractUrlParams = currentSettings.autoRenameExtractUrlParams
                ) ?: "download.bin"
            }

            val category = CapabilityProber.classifyCategory(baseName, null)
            val safeName = if (!hasExplicitCustomName && currentSettings.autoRenameEnabled) {
                val seq = settingsDataStore.incrementAutoRenameCounter()
                SmartAutoRenamer.applyPattern(
                    originalFileName = baseName,
                    sourceUrl = trimmed,
                    pattern = currentSettings.autoRenamePattern,
                    sequenceNumber = seq,
                    calendarSystem = currentSettings.calendarSystem,
                    category = category,
                    locale = ContextLocale.of(context)
                )
            } else {
                baseName
            }

            val now = System.currentTimeMillis()
            val scheduleAllowedNow = !currentSettings.smartScheduleEnabled || smartScheduleController.isWithinWindow(
                nowMs = now,
                startHour = currentSettings.smartScheduleStartHour,
                startMinute = currentSettings.smartScheduleStartMinute,
                endHour = currentSettings.smartScheduleEndHour,
                endMinute = currentSettings.smartScheduleEndMinute
            )
            val manualOverride = forceManualStart && enqueueMode == EnqueueMode.START_NOW
            val (initialStatus, initialPauseReason) = when {
                enqueueMode == EnqueueMode.ADD_PAUSED -> DownloadStatus.PAUSED to PauseReason.USER
                enqueueMode == EnqueueMode.SCHEDULE_QUEUE -> DownloadStatus.PAUSED to PauseReason.SCHEDULE_WINDOW
                !manualOverride && currentSettings.smartScheduleEnabled && !scheduleAllowedNow -> {
                    DownloadStatus.PAUSED to PauseReason.SCHEDULE_WINDOW
                }
                else -> DownloadStatus.QUEUED to PauseReason.NONE
            }

            val normalizedProxyHost = proxyHost
                ?.let { NativeProxyController.normalizeProxyHost(it) }
                ?.takeIf { it.isNotBlank() }
            val validCustomProxy = (proxyMode == PerLinkProxyMode.HTTP || proxyMode == PerLinkProxyMode.SOCKS5) &&
                    normalizedProxyHost != null &&
                    NativeProxyController.isValidHostAndPort(normalizedProxyHost, proxyPort)
            val effectiveProxyMode = when {
                proxyMode == PerLinkProxyMode.DIRECT -> PerLinkProxyMode.DIRECT
                validCustomProxy -> proxyMode
                else -> PerLinkProxyMode.DEFAULT
            }
            val safeProxyUser = if (validCustomProxy) {
                proxyUsername?.trim()?.take(256)?.takeIf { it.isNotBlank() }
            } else null
            val sealedProxyPass = if (validCustomProxy && safeProxyUser != null) {
                nativeProxyController.sealPerLinkPassword(
                    aliasKey = "per-link-proxy-$now",
                    rawPassword = proxyPassword
                )
            } else null

            val entity = DownloadEntity(
                url = trimmed,
                host = host,
                path = path,
                fileName = safeName,
                category = category,
                status = initialStatus,
                pauseReason = initialPauseReason,
                connectionCount = connections.coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST),
                speedLimitBytesPerSec = speedLimitKbps.coerceAtLeast(0L) * 1024L,
                allowInsecureHttp = allowInsecureHttp,
                expectedSha256 = expectedSha256?.trim()?.takeIf { it.isNotBlank() },
                destinationTreeUri = destinationTreeUri,
                scheduledAt = scheduledAt,
                scheduleMode = scheduleMode,
                isPrivate = isPrivate,
                createdAt = now,
                manualOverride = manualOverride,
                proxyMode = effectiveProxyMode.name,
                proxyHost = if (validCustomProxy) normalizedProxyHost else null,
                proxyPort = if (validCustomProxy) proxyPort else 0,
                proxyUsername = safeProxyUser,
                proxyPasswordBlob = sealedProxyPass,
                originPageUrl = cleanOriginPageUrl
            )
            repository.enqueue(
                entity = entity,
                userAgent = userAgent,
                referer = referer,
                originHost = originHost ?: host,
                rawCookie = cookie,
                startImmediately = initialStatus == DownloadStatus.QUEUED && scheduledAt == null
            )
            if (onEnqueued != null) {
                withContext(dispatchers.main) { onEnqueued() }
            }
        }
    }
    fun importBulkUrls(
        rawText: String,
        allowInsecureHttp: Boolean = settings.value.allowInsecureHttp,
        enqueueMode: EnqueueMode = EnqueueMode.START_NOW,
        originPageUrl: String? = null,
        referer: String? = null,
        userAgent: String? = null,
        cookiesByUrl: Map<String, String> = emptyMap(),
        onCompleted: ((String) -> Unit)? = null
    ) {
        viewModelScope.launch {
            val cleanOrigin = originPageUrl?.trim()?.takeIf { it.isNotBlank() }
            val cleanReferer = referer?.trim()?.takeIf { it.isNotBlank() } ?: cleanOrigin
            val cleanUa = userAgent?.trim()?.takeIf { it.isNotBlank() }
            val (parsed, results) = withContext(dispatchers.io) {
                val parsedBatch = BatchParser.parse(rawText)
                if (parsedBatch.accepted.isEmpty()) {
                    parsedBatch to emptyList()
                } else {
                    val defaultTreeUri = settingsDataStore.settings.first().defaultDestinationTreeUri
                    val outcomes = addDownloadUseCase.addAll(
                        parsedBatch.accepted.map { url ->
                            val frozenCookie = cookiesByUrl[url]
                                ?: cookiesByUrl[url.trim().substringBefore('#')]
                            AddDownloadUseCase.Request(
                                url = url,
                                allowInsecureHttp = allowInsecureHttp,
                                destinationTreeUri = defaultTreeUri,
                                acceptDuplicateWarning = true,
                                userAgent = cleanUa,
                                referer = cleanReferer,
                                cookieHeader = frozenCookie,
                                enqueueMode = enqueueMode,
                                originPageUrl = cleanOrigin
                            )
                        }
                    )
                    parsedBatch to outcomes
                }
            }
            if (parsed.accepted.isEmpty()) {
                val emptyMsg = context.getString(R.string.error_no_valid_urls)
                if (onCompleted != null) {
                    onCompleted(emptyMsg)
                } else {
                    _statusBanner.value = emptyMsg
                }
                return@launch
            }
            val created = results.count {
                it.second is AddDownloadUseCase.Outcome.Created ||
                        it.second is AddDownloadUseCase.Outcome.DuplicateWarning
            }
            val insecure = results.count { it.second is AddDownloadUseCase.Outcome.InsecureHttpRefused }
            val rejected = parsed.rejected.size
            val summaryRes = when (enqueueMode) {
                EnqueueMode.ADD_PAUSED -> R.string.bulk_import_paused_summary
                EnqueueMode.SCHEDULE_QUEUE -> R.string.bulk_import_scheduled_summary
                EnqueueMode.START_NOW -> R.string.bulk_import_summary
            }
            val summary = context.getString(
                summaryRes,
                created,
                insecure,
                rejected
            )
            if (onCompleted != null) {
                onCompleted(summary)
            } else {
                _statusBanner.value = summary
            }
        }
    }
    fun pause(id: Long) = viewModelScope.launch(dispatchers.io) { repository.pause(id) }
    fun resume(id: Long) = viewModelScope.launch(dispatchers.io) {
        repository.resume(id, manualOverride = true)
    }
    fun cancel(id: Long) = viewModelScope.launch(dispatchers.io) { repository.cancel(id) }
    fun retry(id: Long) = viewModelScope.launch(dispatchers.io) {
        repository.retry(id, manualOverride = true)
    }
    fun revalidate(id: Long) = viewModelScope.launch(dispatchers.io) {
        repository.revalidate(id, manualOverride = true)
    }
    fun restart(id: Long) = viewModelScope.launch(dispatchers.io) {
        repository.restart(id, manualOverride = true)
    }
    fun deleteRecord(id: Long) = viewModelScope.launch(dispatchers.io) {
        cleanupTorrentHandle(id)
        val existing = downloadDao.getById(id)
        if (existing?.status != DownloadStatus.COMPLETED) {
            stagingManager.delete(id)
        }
        repository.deleteRecord(id)
    }

    fun pauseDownloads(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(dispatchers.io) {
            repository.pauseMany(ids)
        }
    }

    fun resumeDownloads(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(dispatchers.io) {
            repository.resumeMany(ids, manualOverride = true)
        }
    }

    fun pauseAllDownloads() {
        viewModelScope.launch(dispatchers.io) {
            val count = repository.pauseAll()
            if (count > 0) {
                val countStr = LocaleNumbers.integer(ContextLocale.of(context)).format(count.toLong())
                _statusBanner.value = context.getString(R.string.downloads_paused_all_banner, countStr)
            }
        }
    }

    fun resumeAllPausedDownloads() {
        viewModelScope.launch(dispatchers.io) {
            val currentSettings = settingsDataStore.settings.first()
            if (currentSettings.smartScheduleEnabled && !isWithinSmartScheduleNow(currentSettings)) {
                _statusBanner.value = context.getString(R.string.pause_reason_schedule_window)
                return@launch
            }
            val stats = downloadsQueueStats.value
            val includeScheduled = stats.userPausedCount == 0
            val count = repository.resumeAllPaused(includeScheduled = includeScheduled)
            if (count > 0) {
                val countStr = LocaleNumbers.integer(ContextLocale.of(context)).format(count.toLong())
                _statusBanner.value = context.getString(R.string.downloads_resumed_all_banner, countStr)
            }
        }
    }

    fun scheduleDownloads(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(dispatchers.io) {
            val currentSettings = settingsDataStore.settings.first()
            val count = repository.scheduleMany(ids)
            if (count > 0) {
                val locale = ContextLocale.of(context)
                val countStr = LocaleNumbers.integer(locale).format(count.toLong())
                val startClock = BidiText.ltr(
                    "${LocaleNumbers.padded(locale, currentSettings.smartScheduleStartHour, 2)}:${
                        LocaleNumbers.padded(locale, currentSettings.smartScheduleStartMinute, 2)
                    }"
                )
                _statusBanner.value = context.getString(R.string.downloads_scheduled_banner, countStr, startClock)
            }
        }
    }

    fun unscheduleDownloads(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(dispatchers.io) {
            val count = repository.unscheduleMany(ids)
            if (count > 0) {
                val countStr = LocaleNumbers.integer(ContextLocale.of(context)).format(count.toLong())
                _statusBanner.value = context.getString(R.string.downloads_unscheduled_banner, countStr)
            }
        }
    }

    fun saveQuickSmartSchedule(
        enabled: Boolean,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        stopAfterQueue: Boolean,
        downloadIdsToSchedule: Collection<Long> = emptyList()
    ) {
        viewModelScope.launch(dispatchers.io) {
            val finalEnabled = enabled || downloadIdsToSchedule.isNotEmpty()
            settingsDataStore.setSmartScheduleWindow(startHour, startMinute, endHour, endMinute)
            settingsDataStore.setSmartScheduleStopAfterQueue(stopAfterQueue)
            settingsDataStore.setSmartScheduleEnabled(finalEnabled)
            smartScheduleController.onScheduleSettingsChanged()

            val locale = ContextLocale.of(context)
            val startClock = BidiText.ltr(
                "${LocaleNumbers.padded(locale, startHour, 2)}:${LocaleNumbers.padded(locale, startMinute, 2)}"
            )
            val endClock = BidiText.ltr(
                "${LocaleNumbers.padded(locale, endHour, 2)}:${LocaleNumbers.padded(locale, endMinute, 2)}"
            )

            if (downloadIdsToSchedule.isNotEmpty()) {
                val count = repository.scheduleMany(downloadIdsToSchedule)
                if (count > 0) {
                    val countStr = LocaleNumbers.integer(locale).format(count.toLong())
                    _statusBanner.value = context.getString(R.string.downloads_scheduled_banner, countStr, startClock)
                }
            } else if (finalEnabled) {
                _statusBanner.value = context.getString(R.string.quick_schedule_saved_banner, startClock, endClock)
            } else {
                _statusBanner.value = context.getString(R.string.quick_schedule_disabled_banner)
            }
        }
    }
    fun deleteDownloads(items: List<DownloadEntity>, deleteFilesFromDevice: Boolean) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            withContext(dispatchers.io) {
                items.forEach { item ->
                    cleanupTorrentHandle(item.id)
                    if (deleteFilesFromDevice) {
                        deletePublishedFileOnDisk(item)
                        stagingManager.delete(item.id)
                    } else if (item.status != DownloadStatus.COMPLETED) {
                        stagingManager.delete(item.id)
                    }
                    repository.deleteRecord(item.id)
                }
            }
            val countStr = LocaleNumbers.integer(ContextLocale.of(context)).format(items.size.toLong())
            _statusBanner.value = context.getString(
                if (deleteFilesFromDevice) R.string.downloads_deleted_with_files else R.string.downloads_removed_from_list,
                countStr
            )
        }
    }

    private suspend fun cleanupTorrentHandle(downloadId: Long) {
        runCatching {
            torrentDao.getByDownloadId(downloadId)?.let { task ->
                torrentSessionManager.removeHandle(task.infoHash)
                torrentSessionManager.clearLiveState(downloadId)
            }
        }
    }
    private fun deletePublishedFileOnDisk(item: DownloadEntity) {
        item.publishTargetUri?.let { uriString ->
            runCatching {
                val uri = Uri.parse(uriString)
                when {
                    uri.scheme == "file" -> {
                        uri.path?.let { path ->
                            val target = File(path)
                            if (target.isDirectory) target.deleteRecursively() else target.delete()
                        }
                    }
                    uri.authority == MediaStore.AUTHORITY -> {
                        context.contentResolver.delete(uri, null, null)
                    }
                    else -> {
                        DocumentFile.fromSingleUri(context, uri)?.delete()
                    }
                }
            }
        }
        runCatching { stagingManager.findExistingPrivateFile(item.fileName, item.category)?.delete() }
    }

    // SAF Destination Picker, Migration & FileProvider actions
    fun onDestinationFolderPicked(uri: Uri) {
        viewModelScope.launch {
            when (destinationValidator.validate(uri)) {
                is DestinationValidator.Result.Valid -> {
                    val persisted = treePersistence.persist(uri)
                    if (persisted) {
                        val previousUri = settings.value.defaultDestinationTreeUri
                        settingsDataStore.setDefaultDestinationTreeUri(uri.toString())
                        if (previousUri != null && previousUri != uri.toString()) {
                            treePersistence.release(Uri.parse(previousUri))
                        }
                        MigrationWorker.enqueue(context)
                    } else {
                        _statusBanner.value = context.getString(R.string.settings_destination_not_writable)
                    }
                }
                DestinationValidator.Result.ForbiddenRoot -> {
                    _statusBanner.value = context.getString(R.string.settings_destination_forbidden)
                }
                DestinationValidator.Result.NotWritable,
                DestinationValidator.Result.ProviderUnavailable -> {
                    _statusBanner.value = context.getString(R.string.settings_destination_not_writable)
                }
            }
        }
    }

    fun resolveDestinationDisplayName(treeUri: String?): String? {
        if (treeUri.isNullOrBlank()) return null
        return runCatching {
            DocumentFile.fromTreeUri(context, Uri.parse(treeUri))?.name
        }.getOrNull()
    }

    fun resolveEffectiveMimeType(fileName: String, storedMime: String?): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        val byExt = when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "torrent" -> "application/x-bittorrent"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "ogg", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "ts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }
        if (!byExt.isNullOrBlank()) return byExt
        val cleanStored = storedMime?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        if (!cleanStored.isNullOrBlank() && cleanStored != "application/octet-stream") {
            return cleanStored
        }
        return "application/octet-stream"
    }

    fun openOrInstallDownload(
        item: DownloadEntity,
        onOpenTorrentUri: (Uri) -> Unit = {}
    ) {
        viewModelScope.launch {
            val isTorrentFile = item.fileName.endsWith(".torrent", ignoreCase = true) &&
                    torrentTasks.value[item.id] == null
            if (isTorrentFile) {
                val uri = resolveFileContentUri(item)
                if (uri != null) {
                    onOpenTorrentUri(uri)
                } else {
                    _statusBanner.value = context.getString(R.string.files_not_accessible)
                }
                return@launch
            }

            val isApk = item.category == FileCategory.APK ||
                    item.fileName.endsWith(".apk", ignoreCase = true) ||
                    item.mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)

            if (isApk) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !context.packageManager.canRequestPackageInstalls()
                ) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(permIntent) }
                    _statusBanner.value = context.getString(R.string.install_permission_required)
                    return@launch
                }

                val apkUri = resolveApkInstallUri(item)
                if (apkUri == null) {
                    _statusBanner.value = context.getString(R.string.files_not_accessible)
                    return@launch
                }
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    context.startActivity(installIntent)
                } catch (_: ActivityNotFoundException) {
                    _statusBanner.value = context.getString(R.string.files_no_app_to_open)
                } catch (_: Exception) {
                    _statusBanner.value = context.getString(R.string.files_not_accessible)
                }
                return@launch
            }

            val target = resolveOpenTarget(item)
            if (target == null) {
                _statusBanner.value = context.getString(R.string.files_not_accessible)
                return@launch
            }

            val (uri, mime) = target
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(viewIntent)
            } catch (_: ActivityNotFoundException) {
                val fallbackMime = when {
                    mime.startsWith("audio/") -> "audio/*"
                    mime.startsWith("video/") -> "video/*"
                    mime.startsWith("image/") -> "image/*"
                    else -> null
                }
                if (fallbackMime != null) {
                    val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, fallbackMime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(fallbackIntent)
                    } catch (_: Exception) {
                        _statusBanner.value = context.getString(R.string.files_no_app_to_open)
                    }
                } else {
                    _statusBanner.value = context.getString(R.string.files_no_app_to_open)
                }
            } catch (_: Exception) {
                _statusBanner.value = context.getString(R.string.files_not_accessible)
            }
        }
    }

    private suspend fun resolveOpenTarget(item: DownloadEntity): Pair<Uri, String>? = withContext(dispatchers.io) {
        val rawUri = item.publishTargetUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (rawUri != null) {
            if (rawUri.scheme == "file") {
                val f = rawUri.path?.let { File(it) }
                if (f != null && f.exists() && f.isDirectory) {
                    val bestFile = f.walkTopDown()
                        .filter { it.isFile }
                        .maxByOrNull { it.length() }
                    if (bestFile != null) {
                        val contentUri = runCatching { FileProviderHelper.uriForFile(context, bestFile) }.getOrNull()
                        if (contentUri != null) {
                            return@withContext contentUri to resolveEffectiveMimeType(bestFile.name, null)
                        }
                    }
                    return@withContext null
                }
            } else if (rawUri.authority != MediaStore.AUTHORITY) {
                val doc = runCatching { DocumentFile.fromSingleUri(context, rawUri) }.getOrNull()
                if (doc != null && doc.exists() && doc.isDirectory) {
                    return@withContext rawUri to DocumentsContract.Document.MIME_TYPE_DIR
                }
            }
        }

        val uri = resolveFileContentUri(item) ?: return@withContext null
        val mime = resolveEffectiveMimeType(item.fileName, item.mimeType)
        uri to mime
    }

    private suspend fun resolveApkInstallUri(item: DownloadEntity): Uri? = withContext(dispatchers.io) {
        val rawUri = item.publishTargetUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (rawUri != null && rawUri.scheme == "file") {
            val f = rawUri.path?.let { File(it) }
            if (f != null && f.exists() && f.isFile && f.name.endsWith(".apk", ignoreCase = true)) {
                return@withContext runCatching { FileProviderHelper.uriForFile(context, f) }.getOrNull()
            }
        }

        val existingPrivate = stagingManager.findExistingPrivateFile(item.fileName, item.category)
        if (existingPrivate != null && existingPrivate.exists() && existingPrivate.name.endsWith(".apk", ignoreCase = true)) {
            return@withContext runCatching { FileProviderHelper.uriForFile(context, existingPrivate) }.getOrNull()
        }

        val sourceUri = resolveFileContentUri(item) ?: return@withContext null
        val cacheDir = File(context.cacheDir, "apk_install").apply { if (!exists()) mkdirs() }
        cacheDir.listFiles()?.forEach { old -> runCatching { old.delete() } }

        val rawSafeName = FileNameSanitizer.sanitize(item.fileName)
        val apkName = if (rawSafeName.endsWith(".apk", ignoreCase = true)) rawSafeName else "$rawSafeName.apk"
        val outFile = File(cacheDir, apkName)

        val copied = runCatching {
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                outFile.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
                true
            } ?: false
        }.getOrDefault(false)

        if (!copied || !outFile.exists() || outFile.length() == 0L) {
            runCatching { outFile.delete() }
            return@withContext null
        }
        runCatching { FileProviderHelper.uriForFile(context, outFile) }.getOrNull()
    }

    suspend fun buildOpenFileIntent(item: DownloadEntity): Intent? {
        val uri = resolveFileContentUri(item) ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, resolveEffectiveMimeType(item.fileName, item.mimeType))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    suspend fun buildShareFileIntent(item: DownloadEntity): Intent? {
        val (uri, mime, displayTitle) = resolveShareTarget(item) ?: return null
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, displayTitle)
            clipData = ClipData.newUri(context.contentResolver, displayTitle, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private suspend fun resolveShareTarget(item: DownloadEntity): Triple<Uri, String, String>? =
        withContext(dispatchers.io) {
            val directUri = resolveFileContentUri(item)
            if (directUri != null) {
                val mime = resolveEffectiveMimeType(item.fileName, item.mimeType)
                return@withContext Triple(directUri, mime, item.fileName)
            }
            val rawUri = item.publishTargetUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (rawUri != null && rawUri.scheme == "file") {
                val dir = rawUri.path?.let { File(it) }
                if (dir != null && dir.exists() && dir.isDirectory) {
                    val bestFile = dir.walkTopDown().filter { it.isFile }.maxByOrNull { it.length() }
                    if (bestFile != null) {
                        val contentUri = runCatching { FileProviderHelper.uriForFile(context, bestFile) }.getOrNull()
                        if (contentUri != null) {
                            return@withContext Triple(
                                contentUri,
                                resolveEffectiveMimeType(bestFile.name, null),
                                bestFile.name
                            )
                        }
                    }
                }
            }
            null
        }
    fun deleteCompletedFile(item: DownloadEntity) {
        deleteDownloads(listOf(item), deleteFilesFromDevice = true)
    }

    suspend fun resolveFileContentUri(item: DownloadEntity): Uri? = withContext(dispatchers.io) {
        item.publishTargetUri?.let { raw ->
            val parsed = runCatching { Uri.parse(raw) }.getOrNull()
            if (parsed != null) {
                if (parsed.scheme == "file") {
                    val f = parsed.path?.let { File(it) }
                    if (f != null && f.exists() && f.isFile) {
                        if (f.name.endsWith(".part", ignoreCase = true)) {
                            val namedTarget = stagingManager.resolveSafePrivateFile(
                                rawFileName = item.fileName,
                                category = item.category,
                                folderRoutingEnabled = settings.value.folderRoutingEnabled
                            )
                            if (namedTarget != null) {
                                val ready = runCatching {
                                    if (!namedTarget.exists() || namedTarget.length() != f.length()) {
                                        f.copyTo(namedTarget, overwrite = true)
                                    }
                                    true
                                }.getOrDefault(false)
                                if (ready) {
                                    return@withContext runCatching { FileProviderHelper.uriForFile(context, namedTarget) }.getOrNull()
                                }
                            }
                        }
                        return@withContext runCatching { FileProviderHelper.uriForFile(context, f) }.getOrNull()
                    }
                } else if (parsed.authority == MediaStore.AUTHORITY) {
                    val exists = runCatching {
                        context.contentResolver.openAssetFileDescriptor(parsed, "r")?.use { true } ?: false
                    }.getOrDefault(false)
                    if (exists) {
                        return@withContext parsed
                    }
                } else {
                    val exists = runCatching {
                        DocumentFile.fromSingleUri(context, parsed)?.exists() == true
                    }.getOrDefault(true)
                    if (exists) {
                        return@withContext parsed
                    }
                }
            }
        }

        val existingPrivate = stagingManager.findExistingPrivateFile(item.fileName, item.category)
        if (existingPrivate != null) {
            return@withContext runCatching { FileProviderHelper.uriForFile(context, existingPrivate) }.getOrNull()
        }

        val stagedFile = stagingManager.stagingFile(item.id)
        if (stagedFile.exists()) {
            val targetPrivate = stagingManager.resolveSafePrivateFile(
                rawFileName = item.fileName,
                category = item.category,
                folderRoutingEnabled = settings.value.folderRoutingEnabled
            ) ?: return@withContext null
            return@withContext runCatching {
                stagedFile.copyTo(targetPrivate, overwrite = true)
                FileProviderHelper.uriForFile(context, targetPrivate)
            }.getOrNull()
        }
        null
    }
    // Background SHA-256 Verification with raw ASCII clipboard copy & Bidi display
    fun verifyFileSha256(item: DownloadEntity) {
        viewModelScope.launch {
            _statusBanner.value = context.getString(R.string.verify_sha256_calculating)
            when (val res = verifyFileUseCase.verify(item.id)) {
                is VerifyFileUseCase.Result.Match -> {
                    TechnicalClipboard.copyTechnical(
                        context = context,
                        label = "SHA-256",
                        rawValue = res.hexRaw,
                        kind = TechnicalClipboard.Kind.HASH
                    )
                    _statusBanner.value = context.getString(R.string.verify_sha256_match, res.hexDisplay)
                }
                is VerifyFileUseCase.Result.Mismatch -> {
                    TechnicalClipboard.copyTechnical(
                        context = context,
                        label = "SHA-256",
                        rawValue = res.actual,
                        kind = TechnicalClipboard.Kind.HASH
                    )
                    _statusBanner.value = context.getString(R.string.verify_sha256_mismatch, res.actualDisplay)
                }
                is VerifyFileUseCase.Result.Computed -> {
                    TechnicalClipboard.copyTechnical(
                        context = context,
                        label = "SHA-256",
                        rawValue = res.hexRaw,
                        kind = TechnicalClipboard.Kind.HASH
                    )
                    _statusBanner.value = context.getString(R.string.verify_sha256_computed, res.hexDisplay)
                }
                VerifyFileUseCase.Result.FileMissing -> {
                    _statusBanner.value = context.getString(R.string.verify_sha256_missing)
                }
                VerifyFileUseCase.Result.NotCompleted -> {
                    _statusBanner.value = context.getString(R.string.verify_sha256_not_completed)
                }
            }
        }
    }

    // Settings mutations
    fun setWifiOnly(enabled: Boolean) = viewModelScope.launch { settingsDataStore.setWifiOnly(enabled) }
    fun setMaxConcurrent(count: Int) = viewModelScope.launch { settingsDataStore.setMaxConcurrent(count) }
    fun setDefaultConnections(count: Int) = viewModelScope.launch {
        settingsDataStore.setDefaultConnections(count.coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST))
    }
    fun setRetryMaxAttempts(attempts: Int) = viewModelScope.launch {
        settingsDataStore.setRetryMaxAttempts(attempts)
    }
    fun setRetryBackoffBaseSeconds(seconds: Int) = viewModelScope.launch {
        settingsDataStore.setRetryBackoffBaseSeconds(seconds)
    }
    fun setPauseBelowBatteryPercent(percent: Int) = viewModelScope.launch {
        settingsDataStore.setPauseBelowBattery(percent)
    }
    fun setGlobalSpeedLimitKbps(kbps: Long) = viewModelScope.launch {
        settingsDataStore.setGlobalSpeedLimit(kbps.coerceAtLeast(0L) * 1024L)
    }
    fun setDuplicatePolicy(policy: DuplicatePolicy) = viewModelScope.launch { settingsDataStore.setDuplicatePolicy(policy) }
    fun setAllowInsecureHttp(allow: Boolean) = viewModelScope.launch { settingsDataStore.setAllowInsecureHttp(allow) }
    fun saveNativeProxy(mode: String, host: String, port: Int, username: String, password: String): Boolean {
        val normalizedHost = NativeProxyController.normalizeProxyHost(host)
        if ((mode == "HTTP" || mode == "SOCKS5") && !NativeProxyController.isValidHostAndPort(normalizedHost, port)) {
            proxyTestJob?.cancel()
            proxyTestJob = null
            _proxyTestState.value = ProxyTestUiState.Error(context.getString(R.string.proxy_test_invalid))
            return false
        }
        clearProxyTestState()
        viewModelScope.launch(dispatchers.io) {
            val safeUsername = username.trim().filter { it >= ' ' && it != '\u007f' }.take(256)
            val encrypted = when {
                safeUsername.isBlank() -> {
                    transientSecretStore.purge("native-proxy-auth")
                    null
                }
                password.isNotEmpty() -> android.util.Base64.encodeToString(
                    transientSecretStore.seal("native-proxy-auth", password),
                    android.util.Base64.NO_WRAP
                )
                else -> settings.value.nativeProxySecretBlob
            }
            settingsDataStore.setNativeProxy(mode, normalizedHost, port, safeUsername, encrypted)
            torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
            _statusBanner.value = context.getString(R.string.proxy_settings_saved)
        }
        return true
    }
    fun setNativeProxyApplyToBrowser(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setNativeProxyApplyToBrowser(enabled)
    }

    fun clearProxyTestState() {
        proxyTestJob?.cancel()
        proxyTestJob = null
        _proxyTestState.value = ProxyTestUiState.Idle
    }

    fun testNativeProxy(mode: String, host: String, port: Int, username: String, password: String) {
        proxyTestJob?.cancel()
        val parsedMode = runCatching { NativeProxyController.Mode.valueOf(mode) }
            .getOrDefault(NativeProxyController.Mode.OFF)
        _proxyTestState.value = ProxyTestUiState.Testing
        proxyTestJob = viewModelScope.launch {
            val result = nativeProxyController.testProxy(
                mode = parsedMode,
                rawHost = host,
                port = port,
                username = username,
                typedPassword = password
            )
            _proxyTestState.value = when (result) {
                is ProxyTestResult.Success -> ProxyTestUiState.Success(result.latencyMs)
                ProxyTestResult.InvalidConfig ->
                    ProxyTestUiState.Error(context.getString(R.string.proxy_test_invalid))
                ProxyTestResult.AuthFailed ->
                    ProxyTestUiState.Error(context.getString(R.string.proxy_test_auth_failed))
                ProxyTestResult.Timeout ->
                    ProxyTestUiState.Error(context.getString(R.string.proxy_test_timeout))
                ProxyTestResult.Unreachable ->
                    ProxyTestUiState.Error(context.getString(R.string.proxy_test_unreachable))
                is ProxyTestResult.UpstreamError ->
                    ProxyTestUiState.Error(context.getString(R.string.proxy_test_upstream_error, result.httpCode))
                is ProxyTestResult.Failed ->
                    ProxyTestUiState.Error(context.getString(R.string.proxy_test_failed, result.reason))
            }
        }
    }

    fun saveSiteProfile(
        hostInput: String, maxConnections: Int, speedLimitKbps: Long, wifiOnly: Boolean,
        bypassProxy: Boolean, userAgent: String, referer: String, authUsername: String, authPassword: String
    ) = viewModelScope.launch(dispatchers.io) {
        val host = SiteProfileCodec.normalizeHost(hostInput)
        if (host.isBlank()) {
            _statusBanner.value = context.getString(R.string.site_profile_invalid_host)
            return@launch
        }
        val current = SiteProfileCodec.decode(settings.value.siteProfilesJson)
        val old = current.firstOrNull { it.host == host }
        val safeAuthUser = authUsername.trim().filter { it >= ' ' && it != '\u007f' }.take(256)
        val encryptedSecret = when {
            safeAuthUser.isBlank() -> {
                transientSecretStore.purge("site-profile-$host")
                null
            }
            authPassword.isNotEmpty() -> android.util.Base64.encodeToString(
                transientSecretStore.seal("site-profile-$host", authPassword),
                android.util.Base64.NO_WRAP
            )
            else -> old?.encryptedAuthPassword
        }
        val updated = SiteProfileRecord(
            host = host,
            maxConnections = maxConnections.coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST),
            speedLimitBytesPerSecond = speedLimitKbps.coerceIn(0L, Long.MAX_VALUE / 1024L) * 1024L,
            wifiOnly = wifiOnly,
            bypassProxy = bypassProxy,
            userAgent = userAgent.trim().filter { it >= ' ' && it != '\u007f' }.take(1024),
            referer = referer.trim().filter { it >= ' ' && it != '\u007f' }.take(2048),
            authUsername = safeAuthUser,
            encryptedAuthPassword = encryptedSecret
        )
        settingsDataStore.setSiteProfilesJson(SiteProfileCodec.encode(current.filterNot { it.host == host } + updated))
        _statusBanner.value = context.getString(R.string.site_profile_saved)
    }

    fun deleteSiteProfile(host: String) = viewModelScope.launch(dispatchers.io) {
        val current = SiteProfileCodec.decode(settings.value.siteProfilesJson)
        settingsDataStore.setSiteProfilesJson(SiteProfileCodec.encode(current.filterNot { it.host == host }))
        transientSecretStore.purge("site-profile-$host")
    }
    fun setDefaultDestination(treeUri: String?) = viewModelScope.launch {
        val previous = settings.value.defaultDestinationTreeUri
        if (treeUri == null && previous != null) {
            treePersistence.release(Uri.parse(previous))
        }
        settingsDataStore.setDefaultDestinationTreeUri(treeUri)
    }
    fun setCalendarSystem(system: CalendarSystem) = viewModelScope.launch { settingsDataStore.setCalendarSystem(system) }
    fun setClipboardMonitor(enabled: Boolean) = viewModelScope.launch { settingsDataStore.setClipboardMonitor(enabled) }
    fun setAutoCloseOnComplete(enabled: Boolean) = viewModelScope.launch { settingsDataStore.setAutoCloseOnComplete(enabled) }
    fun setCompletionSoundEnabled(enabled: Boolean) = viewModelScope.launch { settingsDataStore.setCompletionSoundEnabled(enabled) }
    fun setCompletionVibrateEnabled(enabled: Boolean) = viewModelScope.launch { settingsDataStore.setCompletionVibrateEnabled(enabled) }
    fun setLogRetention(policy: LogRetentionPolicy) = viewModelScope.launch { settingsDataStore.setLogRetention(policy) }
    fun setThemeMode(mode: ThemeMode) = viewModelScope.launch { settingsDataStore.setThemeMode(mode) }
    fun setUsePersianFont(use: Boolean) = viewModelScope.launch { settingsDataStore.setUsePersianFont(use) }
    fun setFontScale(scale: Float) = viewModelScope.launch { settingsDataStore.setFontScale(scale) }
    fun setLayoutDensity(density: LayoutDensity) = viewModelScope.launch { settingsDataStore.setLayoutDensity(density) }
    fun setAnimationLevel(level: AnimationLevel) = viewModelScope.launch { settingsDataStore.setAnimationLevel(level) }
    fun setCornerStyle(style: CornerStyle) = viewModelScope.launch { settingsDataStore.setCornerStyle(style) }
    fun setProgressStyle(style: ProgressStyle) = viewModelScope.launch { settingsDataStore.setProgressStyle(style) }
    fun setExportIncludeFullUrls(include: Boolean) = viewModelScope.launch {
        settingsDataStore.setExportIncludeFullUrls(include)
    }
    fun setDefaultSearchEngine(engineId: String) = viewModelScope.launch {
        settingsDataStore.setDefaultSearchEngine(engineId)
    }

    // Smart Auto-Renaming & Folder Routing mutations
    fun setAutoRenameEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setAutoRenameEnabled(enabled)
    }

    fun setAutoRenameExtractUrlParams(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setAutoRenameExtractUrlParams(enabled)
    }

    fun setAutoRenamePattern(pattern: String) = viewModelScope.launch {
        settingsDataStore.setAutoRenamePattern(pattern)
    }

    fun resetAutoRenameCounter() = viewModelScope.launch {
        settingsDataStore.resetAutoRenameCounter()
    }
    fun setFolderRoutingEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setFolderRoutingEnabled(enabled)
    }

    fun setGroupRelatedDownloads(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setGroupRelatedDownloads(enabled)
    }
    // Data Cap Manager mutations (separate Wi-Fi & Cellular caps)
    fun setWifiCapEnabled(enabled: Boolean) = viewModelScope.launch {
        dataQuotaManager.setWifiCapEnabled(enabled)
    }

    fun setWifiCapMb(megabytes: Long) = viewModelScope.launch {
        dataQuotaManager.setWifiCapBytes(megabytes.coerceAtLeast(0L) * 1024L * 1024L)
    }

    fun resetWifiUsed() = viewModelScope.launch {
        dataQuotaManager.resetWifiUsed()
        _statusBanner.value = context.getString(R.string.data_cap_usage_reset)
    }

    fun setCellularCapEnabled(enabled: Boolean) = viewModelScope.launch {
        dataQuotaManager.setCellularCapEnabled(enabled)
    }

    fun setCellularCapMb(megabytes: Long) = viewModelScope.launch {
        dataQuotaManager.setCellularCapBytes(megabytes.coerceAtLeast(0L) * 1024L * 1024L)
    }

    fun resetCellularUsed() = viewModelScope.launch {
        dataQuotaManager.resetCellularUsed()
        _statusBanner.value = context.getString(R.string.data_cap_usage_reset)
    }

    // Smart Scheduler mutations
    fun setSmartScheduleEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setSmartScheduleEnabled(enabled)
        smartScheduleController.onScheduleSettingsChanged()
    }

    fun setSmartScheduleWindow(
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int
    ) = viewModelScope.launch {
        settingsDataStore.setSmartScheduleWindow(startHour, startMinute, endHour, endMinute)
        smartScheduleController.onScheduleSettingsChanged()
    }

    fun setSmartScheduleStopAfterQueue(stopAfterQueue: Boolean) = viewModelScope.launch {
        settingsDataStore.setSmartScheduleStopAfterQueue(stopAfterQueue)
    }

    fun canScheduleExactAlarms(): Boolean = smartScheduleController.canScheduleExactAlarms()

    fun isWithinSmartScheduleNow(s: AppSettings): Boolean =
        smartScheduleController.isWithinWindow(
            nowMs = System.currentTimeMillis(),
            startHour = s.smartScheduleStartHour,
            startMinute = s.smartScheduleStartMinute,
            endHour = s.smartScheduleEndHour,
            endMinute = s.smartScheduleEndMinute
        )
    // Floating Speed Window mutations
    fun canDrawOverlays(): Boolean = floatingSpeedOverlayController.canDrawOverlays()

    fun setFloatingSpeedWindowEnabled(enabled: Boolean) = viewModelScope.launch {
        floatingSpeedOverlayController.start()
        settingsDataStore.setFloatingSpeedWindowEnabled(enabled)
    }

    fun setFloatingSpeedOnlyWhenActive(onlyWhenActive: Boolean) = viewModelScope.launch {
        settingsDataStore.setFloatingSpeedOnlyWhenActive(onlyWhenActive)
    }

    fun resetFloatingSpeedPosition() {
        floatingSpeedOverlayController.resetPosition()
    }

    // Torrent & Magnet controls & settings
    fun finishTorrentSeeding(downloadId: Long) {
        torrentSessionManager.requestFinishSeeding(downloadId)
    }

    fun setTorrentStopSeedingOnComplete(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setTorrentStopSeedingOnComplete(enabled)
        torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
    }

    fun setTorrentShareRatioLimit(ratio: Float) = viewModelScope.launch {
        settingsDataStore.setTorrentShareRatioLimit(ratio)
        torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
    }

    fun setTorrentDownloadSpeedLimitKbps(kbps: Long) = viewModelScope.launch {
        settingsDataStore.setTorrentDownloadSpeedLimit(kbps.coerceAtLeast(0L) * 1024L)
        torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
    }

    fun setTorrentUploadSpeedLimitKbps(kbps: Long) = viewModelScope.launch {
        settingsDataStore.setTorrentUploadSpeedLimit(kbps.coerceAtLeast(0L) * 1024L)
        torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
    }

    fun setTorrentEncryptionMode(mode: String) = viewModelScope.launch {
        settingsDataStore.setTorrentEncryptionMode(mode)
        torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
    }

    fun setTorrentWifiOnly(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setTorrentWifiOnly(enabled)
        torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
    }

    fun setTorrentMaxConnections(maxConnections: Int) = viewModelScope.launch {
        settingsDataStore.setTorrentMaxConnections(maxConnections)
        torrentSessionManager.applyGlobalSettings(settingsDataStore.settings.first())
    }

    fun setTorrentSequentialDownloadDefault(enabled: Boolean) = viewModelScope.launch {
        settingsDataStore.setTorrentSequentialDownloadDefault(enabled)
    }

    // Per-app language delegated strictly to LocaleController
    fun setLanguage(language: LocaleController.Language) {
        localeController.setLanguage(language)
    }

    fun setAppLanguage(tag: String?) {
        localeController.setLanguage(LocaleController.Language.fromTag(tag.orEmpty()))
    }
    // Theme Studio
    fun saveAndApplyCustomTheme(name: String, tokens: ThemeTokens) {
        viewModelScope.launch {
            val id = "custom_${System.currentTimeMillis()}"
            themeProfileDao.upsert(
                ThemeProfileEntity(
                    id = id,
                    name = name.ifBlank { "Custom Theme" },
                    tokensJson = ThemeTokens.toJson(tokens),
                    isBuiltIn = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
            settingsDataStore.setActiveTheme(id)
            settingsDataStore.setFontScale(tokens.fontScale)
            settingsDataStore.setLayoutDensity(tokens.density)
            settingsDataStore.setAnimationLevel(tokens.animationLevel)
            settingsDataStore.setCornerStyle(tokens.cornerStyle)
            settingsDataStore.setProgressStyle(tokens.progressStyle)
        }
    }

    fun applyThemeProfile(id: String) {
        viewModelScope.launch {
            settingsDataStore.setActiveTheme(id)
            val builtIn = ThemeTokens.builtInPresets.firstOrNull { it.id == id }
            if (builtIn != null) {
                settingsDataStore.setThemeMode(builtIn.mode)
            } else {
                themeProfileDao.getById(id)?.let { profile ->
                    ThemeTokens.fromJson(profile.tokensJson)?.let { saved ->
                        settingsDataStore.setFontScale(saved.fontScale)
                        settingsDataStore.setLayoutDensity(saved.density)
                        settingsDataStore.setAnimationLevel(saved.animationLevel)
                        settingsDataStore.setCornerStyle(saved.cornerStyle)
                        settingsDataStore.setProgressStyle(saved.progressStyle)
                    }
                }
            }
        }
    }

    fun resetToDefaultTheme() {
        viewModelScope.launch {
            settingsDataStore.setActiveTheme("default_light")
            settingsDataStore.setThemeMode(ThemeMode.LIGHT)
            settingsDataStore.setFontScale(1.0f)
            settingsDataStore.setLayoutDensity(LayoutDensity.STANDARD)
            settingsDataStore.setAnimationLevel(AnimationLevel.FULL)
            settingsDataStore.setCornerStyle(CornerStyle.ROUND)
            settingsDataStore.setProgressStyle(ProgressStyle.CLASSIC_BAR)
        }
    }
    fun deleteCustomTheme(id: String) {
        viewModelScope.launch {
            themeProfileDao.deleteCustomById(id)
            if (settings.value.activeThemeId == id) {
                settingsDataStore.setActiveTheme("default_light")
                settingsDataStore.setThemeMode(ThemeMode.LIGHT)
            }
        }
    }
    // SAF JSON Export / Import
    fun exportBackupToSafUri(uri: Uri) {
        viewModelScope.launch {
            val includeFull = settings.value.exportIncludeFullUrls
            when (val res = dataExporter.exportToUri(uri, includeFull)) {
                is DataExporter.ExportOutcome.Success -> {
                    _statusBanner.value = context.getString(
                        R.string.backup_export_success,
                        res.downloadCount,
                        res.redactedUrlCount
                    )
                }
                is DataExporter.ExportOutcome.Failure -> {
                    _statusBanner.value = context.getString(R.string.backup_export_failed, res.reason)
                }
            }
        }
    }

    fun importBackupFromSafUri(uri: Uri) {
        viewModelScope.launch {
            handleImportOutcome(dataImporter.importFromUri(uri))
        }
    }

    suspend fun buildExportJson(includeFullUrls: Boolean): String =
        dataExporter.exportToJsonString(includeFullUrls)

    fun importBackupJson(rawJson: String) {
        viewModelScope.launch {
            handleImportOutcome(dataImporter.importFromJsonString(rawJson))
        }
    }

    private fun handleImportOutcome(outcome: DataImporter.ImportOutcome) {
        _statusBanner.value = when (outcome) {
            is DataImporter.ImportOutcome.Success -> context.getString(
                R.string.backup_import_success,
                outcome.importedDownloads,
                outcome.importedThemes,
                outcome.skippedDuplicates
            )
            is DataImporter.ImportOutcome.UnsupportedVersion -> context.getString(
                R.string.backup_import_unsupported_version,
                outcome.foundVersion
            )
            is DataImporter.ImportOutcome.InvalidFormat -> context.getString(
                R.string.backup_import_invalid,
                outcome.reason
            )
        }
    }

    // Browser Bookmarks, History & Tab Persistence
    fun addBookmark(title: String, url: String) {
        if (url.isBlank() || url == "about:blank") return
        viewModelScope.launch(dispatchers.io) {
            browserDao.insertBookmark(
                BookmarkEntity(
                    title = title.ifBlank { url },
                    url = url,
                    createdAt = System.currentTimeMillis()
                )
            )
            _statusBanner.value = context.getString(R.string.browser_bookmark_saved)
        }
    }

    fun toggleBookmark(title: String, url: String) {
        if (url.isBlank() || url == "about:blank") return
        viewModelScope.launch(dispatchers.io) {
            if (browserDao.isBookmarked(url)) {
                browserDao.deleteBookmarkByUrl(url)
                _statusBanner.value = context.getString(R.string.browser_bookmark_removed)
            } else {
                browserDao.insertBookmark(
                    BookmarkEntity(
                        title = title.ifBlank { url },
                        url = url,
                        createdAt = System.currentTimeMillis()
                    )
                )
                _statusBanner.value = context.getString(R.string.browser_bookmark_saved)
            }
        }
    }

    fun deleteBookmark(id: Long) = viewModelScope.launch(dispatchers.io) { browserDao.deleteBookmark(id) }

    fun recordHistory(title: String, url: String, isPrivate: Boolean) {
        if (isPrivate || url.isBlank() || url == "about:blank") return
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
        _statusBanner.value = context.getString(R.string.browser_history_cleared)
    }

    suspend fun loadPersistedTabs(): List<BrowserTabEntity> = withContext(dispatchers.io) {
        browserDao.loadTabs()
    }

    fun persistBrowserTabs(tabs: List<BrowserTabEntity>) {
        viewModelScope.launch(dispatchers.io) {
            browserDao.replaceAllTabs(tabs)
        }
    }
    private fun CategoryIndex.Group.toDbCategory(): String = when (this) {
        CategoryIndex.Group.ALL -> "ALL"
        CategoryIndex.Group.VIDEOS -> FileCategory.VIDEO.name
        CategoryIndex.Group.AUDIO -> FileCategory.AUDIO.name
        CategoryIndex.Group.DOCUMENTS -> FileCategory.DOCUMENT.name
        CategoryIndex.Group.ARCHIVES -> FileCategory.ARCHIVE.name
        CategoryIndex.Group.APKS -> FileCategory.APK.name
        CategoryIndex.Group.IMAGES -> FileCategory.IMAGE.name
        CategoryIndex.Group.OTHER -> FileCategory.OTHER.name
    }
}

/** Natural, locale-independent filename ordering: file2 sorts before file10. */
internal object NaturalFileNameSort {
    private val tokenPattern = Regex("\\d+|\\D+")

    private data class SortKey(val original: String, val tokens: List<String>)

    private fun key(value: String) = SortKey(
        value,
        tokenPattern.findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()
    )

    /** Decorate-sort-undecorate so each filename is tokenized once per sort operation. */
    fun <T> sorted(values: List<T>, name: (T) -> String): List<T> {
        val keys = values.map { it to key(name(it)) }
        return keys.sortedWith { left, right -> compareKeys(left.second, right.second) }.map { it.first }
    }

    private fun compareKeys(left: SortKey, right: SortKey): Int {
        val a = left.tokens
        val b = right.tokens
        val shared = minOf(a.size, b.size)
        var result = 0
        for (i in 0 until shared) {
            val x = a[i]
            val y = b[i]
            result = if (x.first().isDigit() && y.first().isDigit()) {
                val nx = x.trimStart('0').ifEmpty { "0" }
                val ny = y.trimStart('0').ifEmpty { "0" }
                when {
                    nx.length != ny.length -> nx.length.compareTo(ny.length)
                    nx != ny -> nx.compareTo(ny)
                    else -> x.length.compareTo(y.length)
                }
            } else {
                x.compareTo(y)
            }
            if (result != 0) break
        }
        if (result == 0) result = a.size.compareTo(b.size)
        if (result == 0) result = left.original.compareTo(right.original, ignoreCase = true)
        return result
    }
}

/** Finds gaps only in clearly labelled episode/part sequences, avoiding arbitrary huge numbers. */
internal object MissingPartGapDetector {
    private const val MAX_SCAN_SPAN = 200
    private const val MAX_REPORTED_GAPS = 20
    private val marker = Regex("(?i)(?:episode|episodes|ep|part|pt)[ ._-]*0*(\\d+)")

    fun find(fileNames: List<String>): List<Int> {
        val groups = linkedMapOf<String, MutableSet<Int>>()
        fileNames.forEach { name ->
            val match = marker.find(name) ?: return@forEach
            val index = match.groupValues[1].toIntOrNull()?.takeIf { it in 1..99_999 } ?: return@forEach
            val key = name.replaceRange(match.range, "{index}")
                .replace(Regex("[ ._-]+"), " ")
                .trim()
                .lowercase(Locale.ROOT)
            groups.getOrPut(key) { linkedSetOf() }.add(index)
        }
        val gaps = sortedSetOf<Int>()
        groups.values.forEach { indices ->
            if (indices.size >= 2) {
                val first = indices.minOrNull() ?: return@forEach
                val last = indices.maxOrNull() ?: return@forEach
                if (last - first in 2..MAX_SCAN_SPAN) {
                    for (n in first..last) {
                        if (n !in indices) {
                            gaps += n
                            if (gaps.size >= MAX_REPORTED_GAPS) return gaps.toList()
                        }
                    }
                }
            }
        }
        return gaps.toList()
    }
}

