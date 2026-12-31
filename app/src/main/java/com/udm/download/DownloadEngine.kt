package com.udm.download

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.udm.capture.DuplicateResolver
import com.udm.common.*
import com.udm.data.*
import com.udm.network.CapabilityProber
import com.udm.network.ConnectivityObserver
import com.udm.network.HostProfileCache
import com.udm.network.NetworkModule
import com.udm.network.NativeProxyController
import com.udm.network.SegmentedHttpClient
import okhttp3.OkHttpClient
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import com.udm.storage.FileNameSanitizer
import com.udm.storage.Publisher
import com.udm.storage.Sha256Verifier
import com.udm.storage.SmartAutoRenamer
import com.udm.storage.StagingManager
import com.udm.storage.StorageSpaceChecker
import com.udm.torrent.TorrentPhase
import com.udm.torrent.TorrentSessionManager
import com.udm.torrent.TorrentTransferRunner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DownloadEngine @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val downloadDao: DownloadDao,
    private val segmentDao: SegmentDao,
    private val analyticsDao: AnalyticsDao,
    private val eventLogWriter: EventLogWriter,
    private val headerProvider: OriginScopedHeaderProvider,
    private val credentialStore: TransientCredentialStore,
    private val settings: SettingsDataStore,
    private val nativeProxyController: NativeProxyController,
    @SegmentedHttpClient private val segmentedHttpClient: OkHttpClient,
    private val completionAlertPlayer: CompletionAlertPlayer,
    private val tsToMp4Remuxer: TsToMp4Remuxer,
    private val prober: CapabilityProber,
    private val connectivity: ConnectivityObserver,
    private val hostProfiles: HostProfileCache,
    private val staging: StagingManager,
    private val publisher: Publisher,
    private val spaceChecker: StorageSpaceChecker,
    private val singleTransfer: SingleConnectionTransfer,
    private val segmentedTransfer: SegmentedTransfer,
    private val hlsTransfer: HlsTransfer,
    private val audioTagInjector: AudioTagInjector,
    private val activeCalls: ActiveTransferRegistry,
    private val verifier: Sha256Verifier,
    private val aggregator: ProgressAggregator,
    private val globalRate: GlobalRateLimiter,
    private val dataQuotaManager: DataQuotaManager,
    private val smartScheduleController: SmartScheduleController,
    private val batteryGuard: BatteryGuard,
    private val duplicateResolver: DuplicateResolver,
    private val torrentDao: TorrentDao,
    private val torrentRunner: TorrentTransferRunner,
    private val torrentSessionManager: TorrentSessionManager,
    private val dispatchers: AppDispatchers
) {
    companion object {
        private const val TAG = "Engine"
        const val LEASE_STALE_MILLIS = 90_000L
        const val HEARTBEAT_MILLIS = 30_000L
        private const val VPN_AUTO_MAX_CONNECTIONS = 6
    }

    enum class Result { COMPLETED, FAILED, PAUSED, CANCELLED, LOST_LEASE, SKIPPED }

    suspend fun execute(downloadId: Long, hostType: ExecutionHost = ExecutionHost.FOREGROUND_SERVICE): Result {
        val entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
        val terminalEscape = entity.requestedAction == RequestedAction.RETRY ||
                entity.requestedAction == RequestedAction.REVALIDATE ||
                entity.requestedAction == RequestedAction.RESTART
        if (entity.status.isTerminal && !terminalEscape) {
            return Result.SKIPPED
        }

        val token = UUID.randomUUID().toString()
        val claimAt = System.currentTimeMillis()
        val claimed = downloadDao.claimLease(
            downloadId, token, hostType, claimAt, claimAt - LEASE_STALE_MILLIS
        )
        if (claimed == 0) {
            RedactingLogger.d(TAG, "Lease busy for $downloadId")
            return Result.LOST_LEASE
        }
        activeCalls.beginLease(downloadId, token)
        val leaseLost = AtomicBoolean(false)
        val leaseLostSignal = CompletableDeferred<Unit>()
        val heartbeatScope = CoroutineScope(SupervisorJob() + dispatchers.io)
        val heartbeat = heartbeatScope.launch {
            while (isActive) {
                delay(HEARTBEAT_MILLIS)
                if (downloadDao.heartbeat(downloadId, token, System.currentTimeMillis()) == 0) {
                    RedactingLogger.w(TAG, "Lease lost mid-transfer for $downloadId; stopping")
                    leaseLost.set(true)
                    leaseLostSignal.complete(Unit)
                    activeCalls.cancelForLease(downloadId, token)
                    break
                }
            }
        }

        return try {
            runUnderLease(downloadId, token, hostType, leaseLost, leaseLostSignal)
        } finally {
            heartbeat.cancel()
            heartbeatScope.cancel()
            activeCalls.cancelForLease(downloadId, token)
            activeCalls.endLease(downloadId, token)
            withContext(NonCancellable) {
                downloadDao.releaseLease(downloadId, token)
                val shouldFinalizeAggregator = !leaseLost.get() ||
                        runCatching { downloadDao.getById(downloadId)?.ownerToken == null }.getOrDefault(false)
                if (shouldFinalizeAggregator) {
                    aggregator.finalizeAndRemove(downloadId)
                }
            }
        }
    }

    suspend fun processOrphanedCommand(downloadId: Long) {
        val initial = downloadDao.getById(downloadId) ?: return
        if (initial.requestedAction != RequestedAction.PAUSE &&
            initial.requestedAction != RequestedAction.CANCEL
        ) {
            return
        }

        val token = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val claimed = downloadDao.claimLease(
            downloadId, token, ExecutionHost.NONE, now, now - LEASE_STALE_MILLIS
        )
        if (claimed == 0) return

        try {
            val entity = downloadDao.getById(downloadId) ?: return
            when (entity.requestedAction) {
                RequestedAction.PAUSE -> {
                    activeCalls.cancelAll(downloadId)
                    val reason = if (entity.pauseReason == PauseReason.SCHEDULE_WINDOW) {
                        PauseReason.SCHEDULE_WINDOW
                    } else {
                        PauseReason.USER
                    }
                    pauseFrom(downloadId, entity.status, reason, token)
                }
                RequestedAction.CANCEL -> {
                    activeCalls.cancelAll(downloadId)
                    finishCancelled(downloadId, token)
                }
                else -> Unit
            }
        } finally {
            withContext(NonCancellable) {
                downloadDao.releaseLease(downloadId, token)
            }
        }
    }

    private suspend fun runUnderLease(
        downloadId: Long,
        token: String,
        hostType: ExecutionHost,
        leaseLost: AtomicBoolean = AtomicBoolean(false),
        leaseLostSignal: CompletableDeferred<Unit> = CompletableDeferred()
    ): Result {
        var entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
        val appSettings = settings.settings.first()
        nativeProxyController.configure(appSettings)
        peekCommand(entity)?.let { command ->
            when (command) {
                RequestedAction.CANCEL -> { finishCancelled(downloadId, token); return Result.CANCELLED }
                RequestedAction.PAUSE -> {
                    val reason = if (entity.pauseReason == PauseReason.SCHEDULE_WINDOW) {
                        PauseReason.SCHEDULE_WINDOW
                    } else {
                        PauseReason.USER
                    }
                    pauseFrom(downloadId, entity.status, reason, token)
                    return Result.PAUSED
                }
                RequestedAction.RETRY -> {
                    downloadDao.transitionToQueuedForCommand(downloadId)
                    entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
                    logEvent(downloadId, EventLogWriter.EventType.RETRIED)
                }
                RequestedAction.REVALIDATE -> {
                    downloadDao.resetForRevalidate(downloadId)
                    downloadDao.transitionToQueuedForCommand(downloadId)
                    entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
                    logEvent(downloadId, EventLogWriter.EventType.REVALIDATED)
                }
                RequestedAction.RESTART -> {
                    segmentDao.deleteForDownload(downloadId)
                    staging.delete(downloadId)
                    downloadDao.resetForRestart(downloadId)
                    downloadDao.transitionToQueuedForCommand(downloadId)
                    entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
                    logEvent(downloadId, EventLogWriter.EventType.RESTARTED)
                }
                else -> downloadDao.clearHandledAction(downloadId, command)
            }
        }

        val initialTargetHost = entity.finalUrl?.let { CapabilityProber.parseHostAndPath(it).first.ifBlank { null } }
            ?: entity.host
        val initialSiteProfile = nativeProxyController.siteProfile(initialTargetHost)
            ?: nativeProxyController.siteProfile(entity.host)
        val torrentTask = torrentDao.getByDownloadId(downloadId)
        val profileWifiOnly = initialSiteProfile?.wifiOnly == true
        val effectiveWifiOnly = (if (torrentTask != null) {
            torrentTask.wifiOnlyOverride ?: (appSettings.wifiOnlyEnabled || appSettings.torrentWifiOnly)
        } else appSettings.wifiOnlyEnabled) || profileWifiOnly

        if (!connectivity.isAllowedByPolicy(effectiveWifiOnly)) {
            pauseFrom(downloadId, entity.status, PauseReason.NETWORK, token)
            return Result.PAUSED
        }
        if (!entity.manualOverride && !smartScheduleController.isAllowedNow()) {
            pauseFrom(downloadId, entity.status, PauseReason.SCHEDULE_WINDOW, token)
            return Result.PAUSED
        }
        dataQuotaManager.ensureInitialized()
        if (dataQuotaManager.isExceededForCurrentNetwork()) {
            pauseFrom(downloadId, entity.status, PauseReason.QUOTA_EXCEEDED, token)
            logEvent(downloadId, EventLogWriter.EventType.QUOTA_DEFERRED)
            return Result.PAUSED
        }
        if (batteryGuard.belowThreshold.value) {
            pauseFrom(downloadId, entity.status, PauseReason.BATTERY, token)
            return Result.PAUSED
        }

        val moved = downloadDao.casToActive(
            id = downloadId,
            from = entity.status,
            to = DownloadStatus.ACTIVE,
            reason = PauseReason.NONE,
            startedAt = entity.startedAt ?: System.currentTimeMillis(),
            token = token,
            host = hostType,
            now = System.currentTimeMillis()
        )
        if (moved == 0) return Result.LOST_LEASE
        entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED

        val activeSessionStartElapsedMs = SystemClock.elapsedRealtime()
        val durationRecorded = AtomicBoolean(false)
        suspend fun recordActiveDurationOnce() {
            if (durationRecorded.compareAndSet(false, true)) {
                val delta = (SystemClock.elapsedRealtime() - activeSessionStartElapsedMs).coerceAtLeast(0L)
                if (delta > 0L) {
                    runCatching { downloadDao.addActiveDuration(downloadId, delta) }
                }
            }
        }

        val stopRequested = AtomicBoolean(false)
        val quotaExceeded = AtomicBoolean(false)
        val scheduleClosed = AtomicBoolean(false)
        val batteryLow = AtomicBoolean(false)
        val stopSignal = CompletableDeferred<Unit>()
        val watcherScope = CoroutineScope(SupervisorJob() + dispatchers.io)
        val leaseWatcher = watcherScope.launch {
            leaseLostSignal.await()
            stopRequested.set(true)
            stopSignal.complete(Unit)
            activeCalls.cancelForLease(downloadId, token)
        }
        val watcher = watcherScope.launch {
            downloadDao.observeById(downloadId).collect { row ->
                val foreignOwner = row != null &&
                        !row.status.isTerminal &&
                        row.ownerToken != token &&
                        row.status != DownloadStatus.PAUSED &&
                        row.requestedAction != RequestedAction.PAUSE &&
                        row.requestedAction != RequestedAction.CANCEL
                if (foreignOwner) {
                    leaseLost.set(true)
                    leaseLostSignal.complete(Unit)
                    stopRequested.set(true)
                    stopSignal.complete(Unit)
                    activeCalls.cancelForLease(downloadId, token)
                    return@collect
                }
                val shouldStop = leaseLost.get() ||
                        row == null ||
                        row.requestedAction == RequestedAction.PAUSE ||
                        row.requestedAction == RequestedAction.CANCEL ||
                        row.status == DownloadStatus.PAUSED ||
                        row.status == DownloadStatus.CANCELLED
                if (shouldStop) {
                    stopRequested.set(true)
                    stopSignal.complete(Unit)
                    activeCalls.cancelForLease(downloadId, token)
                }
            }
        }
        val quotaWatcher = watcherScope.launch {
            dataQuotaManager.quotaExceededSignal.collect {
                if (dataQuotaManager.isExceededForCurrentNetwork()) {
                    quotaExceeded.set(true)
                    stopRequested.set(true)
                    stopSignal.complete(Unit)
                    activeCalls.cancelForLease(downloadId, token)
                }
            }
        }
        val scheduleWatcher = watcherScope.launch {
            smartScheduleController.windowClosedSignal.collect {
                val latest = downloadDao.getById(downloadId)
                if (latest?.manualOverride == true) return@collect
                scheduleClosed.set(true)
                stopRequested.set(true)
                stopSignal.complete(Unit)
                activeCalls.cancelForLease(downloadId, token)
            }
        }
        val batteryWatcher = watcherScope.launch {
            batteryGuard.belowThreshold.collect { below ->
                if (below) {
                    batteryLow.set(true)
                    stopRequested.set(true)
                    stopSignal.complete(Unit)
                    activeCalls.cancelForLease(downloadId, token)
                    return@collect
                }
            }
        }

        try {
            if (torrentTask != null) {
                logEvent(downloadId, EventLogWriter.EventType.STARTED)
                val torrentOutcome = torrentRunner.run(
                    downloadId = downloadId,
                    leaseToken = token,
                    initialEntity = entity,
                    initialTask = torrentTask,
                    appSettings = appSettings,
                    stopRequested = stopRequested,
                    quotaExceeded = quotaExceeded,
                    scheduleClosed = scheduleClosed,
                    leaseLost = leaseLost
                )
                if (leaseLost.get()) return Result.LOST_LEASE
                return withContext(NonCancellable) {
                    when (torrentOutcome) {
                        is TorrentTransferRunner.RunOutcome.Completed -> {
                            recordActiveDurationOnce()
                            notifyCompletionAlert()
                            Result.COMPLETED
                        }
                        TorrentTransferRunner.RunOutcome.Cancelled -> {
                            finishCancelled(downloadId, token)
                            Result.CANCELLED
                        }
                        is TorrentTransferRunner.RunOutcome.Paused -> {
                            if (torrentOutcome.reason == PauseReason.NETWORK) {
                                pauseFrom(downloadId, DownloadStatus.ACTIVE, PauseReason.NETWORK, token)
                                Result.PAUSED
                            } else {
                                handlePauseCommand(
                                    downloadId = downloadId,
                                    token = token,
                                    pausedByQuota = quotaExceeded.get() || torrentOutcome.reason == PauseReason.QUOTA_EXCEEDED,
                                    pausedBySchedule = scheduleClosed.get() || torrentOutcome.reason == PauseReason.SCHEDULE_WINDOW,
                                    pausedByBattery = batteryLow.get()
                                )
                            }
                        }
                        is TorrentTransferRunner.RunOutcome.Failed -> {
                            if (stopRequested.get() || isStopPendingInDb(downloadId)) {
                                handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                            } else {
                                fail(downloadId, torrentOutcome.error, entity.retryCount, appSettings, token)
                                Result.FAILED
                            }
                        }
                    }
                }
            }
            val perLinkProxy = nativeProxyController.resolvePerLinkProxy(
                modeRaw = entity.proxyMode,
                host = entity.proxyHost,
                port = entity.proxyPort,
                username = entity.proxyUsername,
                passwordBlob = entity.proxyPasswordBlob
            )
            val perLinkClient = nativeProxyController.clientFor(segmentedHttpClient, perLinkProxy, downloadId)

            var isHlsStream = HlsPlaylistParser.isHlsUrl(entity.url, entity.mimeType) ||
                    HlsPlaylistParser.isHlsUrl(entity.finalUrl, entity.mimeType) ||
                    hlsTransfer.stateFileFor(staging.stagingFile(downloadId)).exists()
            if (!isHlsStream && entity.finalUrl == null) {
                val probeDeferred = watcherScope.async { probe(entity, appSettings, perLinkClient) }
                val probed = select<AppResult<DownloadEntity>?> {
                    probeDeferred.onAwait { it }
                    stopSignal.onAwait {
                        activeCalls.cancelForLease(downloadId, token)
                        probeDeferred.cancel()
                        null
                    }
                }
                if (leaseLost.get()) return Result.LOST_LEASE
                if (probed == null || stopRequested.get() || isStopPendingInDb(downloadId)) {
                    return withContext(NonCancellable) {
                        handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                    }
                }

                when (probed) {
                    is AppResult.Failure -> {
                        if (isStopPendingInDb(downloadId)) {
                            return withContext(NonCancellable) {
                                handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                            }
                        }
                        fail(downloadId, probed.error, entity.retryCount, appSettings, token)
                        return Result.FAILED
                    }
                    is AppResult.Success -> entity = probed.value
                }

                isHlsStream = HlsPlaylistParser.isHlsUrl(entity.url, entity.mimeType) ||
                        HlsPlaylistParser.isHlsUrl(entity.finalUrl, entity.mimeType) ||
                        hlsTransfer.stateFileFor(staging.stagingFile(downloadId)).exists()

                if (leaseLost.get()) return Result.LOST_LEASE
                if (stopRequested.get() || isStopPendingInDb(downloadId)) {
                    return withContext(NonCancellable) {
                        handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                    }
                }
                when (val dup = duplicateResolver.check(entity)) {
                    is DuplicateResolver.Verdict.DuplicateOf -> {
                        val isExistingInFlight = dup.status == DownloadStatus.ACTIVE ||
                                dup.status == DownloadStatus.QUEUED ||
                                dup.status == DownloadStatus.VERIFYING ||
                                dup.status == DownloadStatus.PUBLISHING
                        val shouldCancel = isExistingInFlight ||
                                appSettings.duplicateFilePolicy == DuplicatePolicy.SKIP
                        if (shouldCancel) {
                            val cancelled = downloadDao.casToFailedForLease(
                                id = downloadId,
                                token = token,
                                to = DownloadStatus.CANCELLED,
                                code = "duplicate",
                                errorClass = ErrorClass.POLICY,
                                finishedAt = System.currentTimeMillis(),
                                retryCount = entity.retryCount,
                                nextRetryAt = null
                            )
                            if (cancelled > 0) {
                                staging.delete(downloadId)
                                credentialStore.purge(downloadId)
                                logRaw(downloadId, "duplicate_of_${dup.existingId}", null, "duplicate")
                                return Result.CANCELLED
                            }
                            return Result.LOST_LEASE
                        }
                    }
                    DuplicateResolver.Verdict.Unique -> Unit
                }
            }

            var resolvedWifiOnly = effectiveWifiOnly
            var isVpnActive = false
            var desiredConns = 1
            var maxConnectionsForDownload = 1
            var canSegment = false
            var effectivePerDownloadLimit = entity.speedLimitBytesPerSec

            fun recomputeHostPolicy(preserveExistingSegments: Boolean) {
                val resolvedTargetUrl = entity.finalUrl ?: entity.url
                val effectiveHost = CapabilityProber.parseHostAndPath(resolvedTargetUrl).first.ifBlank { entity.host }
                val effectiveSiteProfile = nativeProxyController.siteProfile(effectiveHost)
                    ?: nativeProxyController.siteProfile(entity.host)
                resolvedWifiOnly = effectiveWifiOnly || (effectiveSiteProfile?.wifiOnly == true)

                val currentNet = connectivity.current()
                isVpnActive = currentNet.isVpnActive
                val requestedConns = entity.connectionCount.coerceAtLeast(0)
                val autoConnections = requestedConns == 0
                val hostAutoCap = hostProfiles.autoConnectionCap(effectiveHost)
                val effectiveAutoCap = if (isVpnActive) {
                    minOf(hostAutoCap, VPN_AUTO_MAX_CONNECTIONS)
                } else {
                    hostAutoCap
                }
                val initialRequest = if (autoConnections) {
                    SegmentPlanner.autoInitialConnections(entity.totalBytes ?: 0L, effectiveAutoCap)
                } else {
                    requestedConns
                }
                val profileConnectionCap = effectiveSiteProfile?.maxConnections?.takeIf { it > 0 }
                val hostCappedConns = minOf(
                    hostProfiles.effectiveMaxConnections(effectiveHost, initialRequest),
                    profileConnectionCap ?: NetworkModule.MAX_CONNECTIONS_PER_HOST
                ).coerceAtLeast(1)
                desiredConns = SegmentPlanner.desiredConnections(entity.totalBytes ?: 0L, hostCappedConns)
                maxConnectionsForDownload = if (autoConnections) {
                    minOf(effectiveAutoCap, profileConnectionCap ?: NetworkModule.MAX_CONNECTIONS_PER_HOST)
                } else {
                    desiredConns
                }
                val segmentableBase = !isHlsStream &&
                        entity.supportsRange &&
                        entity.validatorType.allowsSegmentation &&
                        (entity.totalBytes ?: 0L) >= SegmentPlanner.MIN_SEGMENTABLE_TOTAL
                canSegment = segmentableBase && (desiredConns > 1 || preserveExistingSegments)

                val profileSpeedLimit = effectiveSiteProfile?.speedLimitBytesPerSecond ?: 0L
                effectivePerDownloadLimit = when {
                    entity.speedLimitBytesPerSec <= 0L -> profileSpeedLimit
                    profileSpeedLimit <= 0L -> entity.speedLimitBytesPerSec
                    else -> minOf(entity.speedLimitBytesPerSec, profileSpeedLimit)
                }
            }
            recomputeHostPolicy(preserveExistingSegments = false)
            if (!connectivity.isAllowedByPolicy(resolvedWifiOnly)) {
                pauseFrom(downloadId, DownloadStatus.ACTIVE, PauseReason.NETWORK, token)
                return Result.PAUSED
            }

            var existingSegments = segmentDao.getForDownload(downloadId)
            if (!canSegment && existingSegments.isNotEmpty()) {
                segmentDao.deleteForDownload(downloadId)
                staging.delete(downloadId)
                downloadDao.updateProgress(downloadId, 0L, token)
                entity = entity.copy(downloadedBytes = 0L)
                existingSegments = emptyList()
            }

            val onDiskBytes = staging.existingBytes(downloadId)
            val existingBytes = if (existingSegments.isNotEmpty()) {
                existingSegments.sumOf { (it.currentByte - it.startByte).coerceIn(0L, it.endByte - it.startByte + 1) }
            } else {
                val recorded = entity.downloadedBytes
                if (recorded in 0..onDiskBytes) recorded else minOf(onDiskBytes, recorded).coerceAtLeast(0L)
            }
            val alreadyStagedBytes = maxOf(existingBytes, onDiskBytes)

            val targetTree = entity.destinationTreeUri ?: appSettings.defaultDestinationTreeUri
            if (spaceChecker.check(entity.totalBytes, targetTree, alreadyStagedBytes) is StorageSpaceChecker.Verdict.Insufficient) {
                fail(
                    downloadId,
                    AppError(ErrorClass.STORAGE, "no_space", "Not enough free space for this download."),
                    entity.retryCount,
                    appSettings,
                    token
                )
                return Result.FAILED
            }

            val network = connectivity.current().type
            aggregator.register(downloadId, token, existingBytes, network)
            logEvent(downloadId, EventLogWriter.EventType.STARTED)

            val perDownloadRate = TokenBucket(effectivePerDownloadLimit)

            val rate: suspend (Int) -> Unit = { bytes ->
                if (!dataQuotaManager.recordBytes(bytes)) {
                    quotaExceeded.set(true)
                    stopRequested.set(true)
                    stopSignal.complete(Unit)
                    activeCalls.cancelForLease(downloadId, token)
                } else {
                    val globalCap = globalRate.bucket.bytesPerSecond
                    val localCap = perDownloadRate.bytesPerSecond
                    if (globalCap > 0L && localCap > 0L) {
                        val slice = (minOf(globalCap, localCap) / 4L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                        var left = bytes
                        while (left > 0) {
                            val chunk = minOf(left, slice)
                            globalRate.bucket.acquire(chunk)
                            perDownloadRate.acquire(chunk)
                            left -= chunk
                        }
                    } else {
                        globalRate.bucket.acquire(bytes)
                        perDownloadRate.acquire(bytes)
                    }
                }
            }
            val isRateLimited: () -> Boolean = {
                val conns = (if (canSegment) maxConnectionsForDownload else 1).coerceAtLeast(1).toLong()
                val activeDownloads = aggregator.activeCount().coerceAtLeast(1).toLong()
                val globalCap = globalRate.bucket.bytesPerSecond
                val localCap = perDownloadRate.bytesPerSecond
                val globalTight = globalCap > 0L && (globalCap / (conns * activeDownloads)) < 32_768L
                val localTight = localCap > 0L && (localCap / conns) < 32_768L
                globalTight || localTight
            }
            val hlsClientOverride = if (PerLinkProxyMode.fromRaw(entity.proxyMode) == PerLinkProxyMode.DEFAULT) {
                null
            } else {
                perLinkClient
            }

            var urlRefreshAttempted = false
            var outcome: TransferOutcome
            while (true) {
                val progressBeforeAttempt = if (!isHlsStream) currentTransferredBytes(downloadId) else 0L
                outcome = when {
                    isHlsStream -> runHls(entity, stopRequested, stopSignal, watcherScope, rate, token, hlsClientOverride)
                    canSegment -> runSegmented(
                        entity = entity,
                        desiredConnections = desiredConns,
                        maxConnections = maxConnectionsForDownload,
                        stopRequested = stopRequested,
                        stopSignal = stopSignal,
                        transferScope = watcherScope,
                        rate = rate,
                        token = token,
                        clientOverride = perLinkClient,
                        isRateLimited = isRateLimited,
                        isVpnActive = isVpnActive
                    )
                    else -> runSingleWithRestart(
                        entity = entity,
                        stopRequested = stopRequested,
                        stopSignal = stopSignal,
                        transferScope = watcherScope,
                        rate = rate,
                        token = token,
                        clientOverride = perLinkClient,
                        isRateLimited = isRateLimited,
                        isVpnActive = isVpnActive
                    )
                }

                val failedStatus = (outcome as? TransferOutcome.Failed)?.error?.httpStatus
                if (!isHlsStream && failedStatus != null && currentTransferredBytes(downloadId) > progressBeforeAttempt) {
                    urlRefreshAttempted = false
                }
                val canRefreshExpiredUrl = !urlRefreshAttempted &&
                        !isHlsStream &&
                        failedStatus in setOf(401, 403, 410) &&
                        !entity.finalUrl.isNullOrBlank() &&
                        entity.finalUrl != entity.url &&
                        !stopRequested.get() &&
                        !leaseLost.get() &&
                        !isStopPendingInDb(downloadId)
                if (!canRefreshExpiredUrl) break

                urlRefreshAttempted = true
                val hasExistingSegments = segmentDao.getForDownload(downloadId).isNotEmpty()
                val refreshed = tryRefreshExpiredFinalUrl(
                    entity = entity,
                    perLinkClient = perLinkClient,
                    stopSignal = stopSignal,
                    watcherScope = watcherScope,
                    hasExistingSegments = hasExistingSegments,
                    token = token
                )
                if (leaseLost.get()) return Result.LOST_LEASE
                if (stopRequested.get() || isStopPendingInDb(downloadId)) {
                    outcome = TransferOutcome.Paused
                    break
                }
                if (refreshed == null) break
                entity = refreshed
                val hadSingleProgress = !hasExistingSegments && staging.existingBytes(downloadId) > 0L
                recomputeHostPolicy(preserveExistingSegments = hasExistingSegments)
                if (hadSingleProgress) {
                    canSegment = false
                }
                perDownloadRate.bytesPerSecond = effectivePerDownloadLimit
                if (!connectivity.isAllowedByPolicy(resolvedWifiOnly)) {
                    pauseFrom(downloadId, DownloadStatus.ACTIVE, PauseReason.NETWORK, token)
                    return Result.PAUSED
                }
            }

            if (leaseLost.get()) {
                return Result.LOST_LEASE
            }
            if (outcome is TransferOutcome.Completed && isHlsStream && entity.expectedSha256.isNullOrBlank()) {
                try {
                    remuxCompletedHlsTs(downloadId) { !stopRequested.get() && !leaseLost.get() }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    if (!stopRequested.get() && !leaseLost.get()) throw cancelled
                }
                if (leaseLost.get()) {
                    return Result.LOST_LEASE
                }
                if (stopRequested.get() || isStopPendingInDb(downloadId)) {
                    return withContext(NonCancellable) {
                        handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                    }
                }
            }
            val callerJob = coroutineContext[Job]
            return withContext(NonCancellable) {
                when (outcome) {
                    is TransferOutcome.Completed -> {
                        recordActiveDurationOnce()
                        finishVerifyAndPublish(
                            downloadId = downloadId,
                            token = token,
                            appSettings = appSettings,
                            stopRequested = stopRequested,
                            leaseLost = leaseLost,
                            quotaExceeded = quotaExceeded,
                            scheduleClosed = scheduleClosed,
                            batteryLow = batteryLow,
                            callerJob = callerJob
                        )
                    }
                    is TransferOutcome.Restarted -> Result.FAILED
                    is TransferOutcome.Paused -> handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                    is TransferOutcome.Failed -> {
                        if (stopRequested.get() || isStopPendingInDb(downloadId)) {
                            handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                        } else if (outcome.error.errorClass == ErrorClass.TRANSIENT &&
                            !connectivity.isAllowedByPolicy(resolvedWifiOnly)
                        ) {
                            pauseFrom(downloadId, DownloadStatus.ACTIVE, PauseReason.NETWORK, token)
                            Result.PAUSED
                        } else {
                            fail(downloadId, outcome.error, entity.retryCount, appSettings, token)
                            Result.FAILED
                        }
                    }
                }
            }
        } finally {
            batteryWatcher.cancel()
            scheduleWatcher.cancel()
            quotaWatcher.cancel()
            watcher.cancel()
            leaseWatcher.cancel()
            watcherScope.cancel()
            activeCalls.cancelForLease(downloadId, token)
            if (!leaseLost.get()) {
                nativeProxyController.releasePerLinkProxy(downloadId)
            }
            withContext(NonCancellable) {
                recordActiveDurationOnce()
                dataQuotaManager.flushNow()
            }
        }
    }

    private suspend fun currentTransferredBytes(downloadId: Long): Long {
        val segments = segmentDao.getForDownload(downloadId)
        return if (segments.isNotEmpty()) {
            segments.sumOf { (it.currentByte - it.startByte).coerceIn(0L, it.endByte - it.startByte + 1) }
        } else {
            staging.existingBytes(downloadId)
        }
    }
    private suspend fun tryRefreshExpiredFinalUrl(
        entity: DownloadEntity,
        perLinkClient: OkHttpClient,
        stopSignal: CompletableDeferred<Unit>,
        watcherScope: CoroutineScope,
        hasExistingSegments: Boolean,
        token: String
    ): DownloadEntity? {
        val headers = buildHeaders(entity.id, entity.url)
        val probeDeferred = watcherScope.async {
            prober.probe(entity.url, entity.allowInsecureHttp, headers, entity.id, perLinkClient)
        }
        val probed = select<AppResult<com.udm.network.ProbeMetadata>?> {
            probeDeferred.onAwait { it }
            stopSignal.onAwait {
                activeCalls.cancelForLease(entity.id, token)
                probeDeferred.cancel()
                null
            }
        } ?: return null

        val meta = (probed as? AppResult.Success)?.value ?: return null
        if (meta.finalUrl == entity.finalUrl) return null
        if (entity.totalBytes != null && meta.totalBytes != null && meta.totalBytes != entity.totalBytes) {
            return null
        }
        if (hasExistingSegments && !meta.supportsRange) return null

        val oldETag = entity.eTag?.trim()?.takeIf { it.isNotEmpty() }
        val newETag = meta.eTag?.trim()?.takeIf { it.isNotEmpty() }
        val bothStrong = oldETag != null && newETag != null &&
                !oldETag.startsWith("W/", ignoreCase = true) &&
                !newETag.startsWith("W/", ignoreCase = true)
        if (bothStrong && oldETag != newETag) return null
        if (!bothStrong) {
            val oldLastMod = entity.lastModified?.trim()?.takeIf { it.isNotEmpty() }
            val newLastMod = meta.lastModified?.trim()?.takeIf { it.isNotEmpty() }
            if (oldLastMod != null && newLastMod != null && oldLastMod != newLastMod) {
                return null
            }
        }

        downloadDao.applyProbeResult(
            id = entity.id,
            totalBytes = entity.totalBytes ?: meta.totalBytes,
            mimeType = entity.mimeType ?: meta.mimeType,
            fileName = entity.fileName,
            finalUrl = meta.finalUrl,
            supportsRange = if (hasExistingSegments) true else meta.supportsRange,
            validatorType = if (entity.validatorType != ValidatorType.NONE) entity.validatorType else meta.validatorType,
            eTag = entity.eTag ?: meta.eTag,
            lastModified = entity.lastModified ?: meta.lastModified,
            normalizedKey = entity.normalizedKey ?: meta.normalizedKey(entity.host, entity.path),
            category = entity.category
        )
        RedactingLogger.w(TAG, "Refreshed expired finalUrl for download ${entity.id}")
        return downloadDao.getById(entity.id)
    }

    private suspend fun isStopPendingInDb(downloadId: Long): Boolean {
        val latest = downloadDao.getById(downloadId) ?: return true
        return latest.status == DownloadStatus.PAUSED ||
                latest.status == DownloadStatus.CANCELLED ||
                latest.requestedAction == RequestedAction.PAUSE ||
                latest.requestedAction == RequestedAction.CANCEL
    }

    private suspend fun runSegmented(
        entity: DownloadEntity,
        desiredConnections: Int,
        maxConnections: Int,
        stopRequested: AtomicBoolean,
        stopSignal: CompletableDeferred<Unit>,
        transferScope: CoroutineScope,
        rate: suspend (Int) -> Unit,
        token: String? = null,
        clientOverride: OkHttpClient? = null,
        isRateLimited: () -> Boolean = { false },
        isVpnActive: Boolean = false
    ): TransferOutcome {
        val total = entity.totalBytes!!
        val ifRangeValidator = when {
            entity.validatorType == ValidatorType.STRONG_ETAG && !entity.eTag.isNullOrBlank() -> entity.eTag
            !entity.lastModified.isNullOrBlank() -> entity.lastModified
            else -> null
        }

        var segments = segmentDao.getForDownload(entity.id)
        val missingStagingWithProgress = segments.any { it.currentByte > it.startByte } &&
                staging.existingBytes(entity.id) == 0L
        if (segments.isNotEmpty() && (!SegmentPlanner.isContiguousCover(segments, total) || missingStagingWithProgress)) {
            RedactingLogger.w(TAG, "Stored segments invalid or staging missing for ${entity.id}; replanning")
            segmentDao.deleteForDownload(entity.id)
            staging.delete(entity.id)
            aggregator.resetProgress(entity.id, 0L)
            token?.let { downloadDao.updateProgress(entity.id, 0L, it) }
            segments = emptyList()
        }
        if (segments.isEmpty()) {
            val connections = SegmentPlanner.desiredConnections(total, desiredConnections)
            segmentDao.insertAll(SegmentPlanner.toEntities(entity.id, SegmentPlanner.plan(total, connections)))
            segments = segmentDao.getForDownload(entity.id)
        }

        val targetUrl = entity.finalUrl ?: entity.url
        val effectiveHost = CapabilityProber.parseHostAndPath(targetUrl).first.ifBlank { entity.host }
        val headers = buildHeaders(entity.id, targetUrl)
        val config = SegmentedTransfer.Config(
            downloadId = entity.id,
            url = targetUrl,
            host = effectiveHost,
            originHost = entity.host,
            allowInsecureHttp = entity.allowInsecureHttp,
            ifRangeValidator = ifRangeValidator,
            expectedETag = entity.eTag,
            expectedLastModified = entity.lastModified,
            totalBytes = total,
            extraHeaders = headers,
            desiredConnections = SegmentPlanner.desiredConnections(total, desiredConnections),
            maxConnections = maxConnections.coerceIn(1, NetworkModule.MAX_CONNECTIONS_PER_HOST),
            isVpnActive = isVpnActive
        )
        val stagingFile = staging.stagingFileFor(entity.id)
        val transferDeferred = transferScope.async(dispatchers.transfer) {
            segmentedTransfer.run(
                config = config,
                stagingFile = stagingFile,
                segments = segments,
                rate = rate,
                shouldContinue = { !stopRequested.get() },
                clientOverride = clientOverride,
                isRateLimited = isRateLimited
            )
        }

        val result = select<SegmentedTransfer.Outcome> {
            transferDeferred.onAwait { it }
            stopSignal.onAwait {
                if (token != null) activeCalls.cancelForLease(entity.id, token) else activeCalls.cancelAll(entity.id)
                transferDeferred.cancel()
                withTimeoutOrNull(1_500L) { transferDeferred.join() }
                SegmentedTransfer.Outcome.Stopped
            }
        }

        return when (result) {
            SegmentedTransfer.Outcome.Completed -> TransferOutcome.Completed
            SegmentedTransfer.Outcome.Stopped -> TransferOutcome.Paused
            is SegmentedTransfer.Outcome.Failed -> TransferOutcome.Failed(result.error)
            is SegmentedTransfer.Outcome.Incompatible -> {
                logRaw(entity.id, "segmentation_abandoned", null, null)
                segmentDao.deleteForDownload(entity.id)
                staging.delete(entity.id)
                downloadDao.markUnsegmentable(entity.id)
                aggregator.resetProgress(entity.id, 0L)
                token?.let { downloadDao.updateProgress(entity.id, 0L, it) }
                val updated = downloadDao.getById(entity.id) ?: return TransferOutcome.Paused
                runSingleWithRestart(
                    entity = updated.copy(downloadedBytes = 0L),
                    stopRequested = stopRequested,
                    stopSignal = stopSignal,
                    transferScope = transferScope,
                    rate = rate,
                    token = token,
                    clientOverride = clientOverride,
                    isRateLimited = isRateLimited,
                    isVpnActive = isVpnActive
                )
            }
        }
    }

    private suspend fun runSingleWithRestart(
        entity: DownloadEntity,
        stopRequested: AtomicBoolean,
        stopSignal: CompletableDeferred<Unit>,
        transferScope: CoroutineScope,
        rate: suspend (Int) -> Unit,
        token: String? = null,
        clientOverride: OkHttpClient? = null,
        isRateLimited: () -> Boolean = { false },
        isVpnActive: Boolean = false
    ): TransferOutcome {
        var result = runSingle(
            entity = entity,
            stopRequested = stopRequested,
            stopSignal = stopSignal,
            transferScope = transferScope,
            rate = rate,
            token = token,
            clientOverride = clientOverride,
            isRateLimited = isRateLimited,
            isVpnActive = isVpnActive
        )
        if (result is TransferOutcome.Restarted) {
            logEvent(entity.id, EventLogWriter.EventType.RESTARTED)
            segmentDao.deleteForDownload(entity.id)
            staging.delete(entity.id)
            aggregator.resetProgress(entity.id, 0L)
            token?.let { downloadDao.updateProgress(entity.id, 0L, it) }
            val fresh = downloadDao.getById(entity.id) ?: entity.copy(downloadedBytes = 0L)
            val retryEntity = fresh.copy(
                downloadedBytes = 0L,
                supportsRange = false
            )
            result = runSingle(
                entity = retryEntity,
                stopRequested = stopRequested,
                stopSignal = stopSignal,
                transferScope = transferScope,
                rate = rate,
                token = token,
                clientOverride = clientOverride,
                isRateLimited = isRateLimited,
                isVpnActive = isVpnActive
            )
            if (result is TransferOutcome.Restarted) {
                result = TransferOutcome.Failed(
                    AppError(ErrorClass.TRANSIENT, "unstable_resource", "File keeps changing on server.")
                )
            }
        }
        return result
    }

    private suspend fun runSingle(
        entity: DownloadEntity,
        stopRequested: AtomicBoolean,
        stopSignal: CompletableDeferred<Unit>,
        transferScope: CoroutineScope,
        rate: suspend (Int) -> Unit,
        token: String? = null,
        clientOverride: OkHttpClient? = null,
        isRateLimited: () -> Boolean = { false },
        isVpnActive: Boolean = false
    ): TransferOutcome {
        val onDisk = staging.existingBytes(entity.id)
        val recorded = entity.downloadedBytes
        val resumeFrom = if (recorded in 0..onDisk) recorded else minOf(onDisk, recorded).coerceAtLeast(0L)

        val targetUrl = entity.finalUrl ?: entity.url
        val headers = buildHeaders(entity.id, targetUrl)

        val raf = staging.openForAppend(entity.id)
        val rafMutex = Mutex()
        val rafClosed = AtomicBoolean(false)

        val cfg = SingleConnectionTransfer.Config(
            downloadId = entity.id,
            url = targetUrl,
            allowInsecureHttp = entity.allowInsecureHttp,
            validator = entity.eTag ?: entity.lastModified,
            supportsRange = entity.supportsRange,
            extraHeaders = headers,
            expectedETag = entity.eTag,
            expectedLastModified = entity.lastModified,
            isVpnActive = isVpnActive
        )

        return try {
            val transferDeferred = transferScope.async(dispatchers.transfer) {
                singleTransfer.runSuspend(
                    config = cfg,
                    raf = raf,
                    startBytes = resumeFrom,
                    acquireRate = rate,
                    shouldContinue = { !stopRequested.get() },
                    onBytes = { absBytes -> aggregator.reportAbsolute(entity.id, absBytes) },
                    rafMutex = rafMutex,
                    clientOverride = clientOverride,
                    isRateLimited = isRateLimited
                )
            }

            select {
                transferDeferred.onAwait { it }
                stopSignal.onAwait {
                    if (token != null) activeCalls.cancelForLease(entity.id, token) else activeCalls.cancelAll(entity.id)
                    transferDeferred.cancel()
                    withTimeoutOrNull(1_500L) { transferDeferred.join() }
                    TransferOutcome.Paused
                }
            }
        } finally {
            withContext(NonCancellable) {
                rafMutex.withLock {
                    if (rafClosed.compareAndSet(false, true)) {
                        runCatching { raf.close() }
                    }
                }
            }
        }
    }

    private suspend fun runHls(
        entity: DownloadEntity,
        stopRequested: AtomicBoolean,
        stopSignal: CompletableDeferred<Unit>,
        transferScope: CoroutineScope,
        rate: suspend (Int) -> Unit,
        token: String? = null,
        clientOverride: OkHttpClient? = null
    ): TransferOutcome {
        val targetUrl = entity.finalUrl ?: entity.url
        val headers = buildHeaders(entity.id, targetUrl)
        val stagingFile = staging.stagingFile(entity.id)
        var resolvedMeta: HlsTransfer.ResolvedMetadata? = null
        var lastTotalUpdateAt = 0L

        val cfg = HlsTransfer.Config(
            downloadId = entity.id,
            url = targetUrl,
            initialFileName = entity.fileName,
            allowInsecureHttp = entity.allowInsecureHttp,
            extraHeaders = headers
        )

        val transferDeferred = transferScope.async(dispatchers.transfer) {
            hlsTransfer.run(
                config = cfg,
                stagingFile = stagingFile,
                acquireRate = rate,
                shouldContinue = { !stopRequested.get() },
                clientOverride = clientOverride,
                onMetadataResolved = { meta ->
                    resolvedMeta = meta
                    downloadDao.applyProbeResult(
                        id = entity.id,
                        totalBytes = null,
                        mimeType = meta.mimeType,
                        fileName = meta.fileName,
                        finalUrl = meta.finalMediaUrl,
                        supportsRange = false,
                        validatorType = ValidatorType.NONE,
                        eTag = null,
                        lastModified = null,
                        normalizedKey = null,
                        category = meta.category
                    )
                },
                onProgress = { writtenBytes, estimatedTotal ->
                    aggregator.reportAbsolute(entity.id, writtenBytes)
                    val meta = resolvedMeta
                    val now = System.currentTimeMillis()
                    if (meta != null && estimatedTotal != null && (now - lastTotalUpdateAt >= 1_500L)) {
                        lastTotalUpdateAt = now
                        downloadDao.applyProbeResult(
                            id = entity.id,
                            totalBytes = estimatedTotal,
                            mimeType = meta.mimeType,
                            fileName = meta.fileName,
                            finalUrl = meta.finalMediaUrl,
                            supportsRange = false,
                            validatorType = ValidatorType.NONE,
                            eTag = null,
                            lastModified = null,
                            normalizedKey = null,
                            category = meta.category
                        )
                    }
                },
                onCompletedExactSize = { exactBytes ->
                    val meta = resolvedMeta
                    if (meta != null) {
                        downloadDao.applyProbeResult(
                            id = entity.id,
                            totalBytes = exactBytes,
                            mimeType = meta.mimeType,
                            fileName = meta.fileName,
                            finalUrl = meta.finalMediaUrl,
                            supportsRange = false,
                            validatorType = ValidatorType.NONE,
                            eTag = null,
                            lastModified = null,
                            normalizedKey = null,
                            category = meta.category
                        )
                    }
                }
            )
        }
        return select {
            transferDeferred.onAwait { it }
            stopSignal.onAwait {
                if (token != null) activeCalls.cancelForLease(entity.id, token) else activeCalls.cancelAll(entity.id)
                transferDeferred.cancel()
                withTimeoutOrNull(1_500L) { transferDeferred.join() }
                TransferOutcome.Paused
            }
        }
    }

    private suspend fun remuxCompletedHlsTs(downloadId: Long, shouldContinue: () -> Boolean) {
        val entity = downloadDao.getById(downloadId) ?: return
        val isTransportStream = entity.mimeType?.substringBefore(';')?.equals("video/mp2t", ignoreCase = true) == true ||
                entity.fileName.substringAfterLast('.', "").equals("ts", ignoreCase = true)
        if (!isTransportStream) return

        val source = staging.stagingFile(downloadId)
        val output = File(source.parentFile, "${source.name}.remux.tmp")
        val backup = File(source.parentFile, "${source.name}.ts-backup")
        val required = source.length() + 64L * 1024L * 1024L
        val available = spaceChecker.availableStagingBytesOrNull()
        if (available == null || available < required) {
            RedactingLogger.w("Engine", "Skipping HLS remux: insufficient or unknown staging space")
            return
        }
        val result = withContext(dispatchers.io) { tsToMp4Remuxer.remux(source, output, shouldContinue) }
        if (!shouldContinue() || result == null) {
            runCatching { output.delete() }
            return
        }

        withContext(NonCancellable) {
            if (!shouldContinue()) {
                runCatching { output.delete() }
                return@withContext
            }
            val oldName = FileNameSanitizer.sanitize(entity.fileName)
            val stem = oldName.substringBeforeLast('.', oldName)
            val newName = FileNameSanitizer.sanitize("$stem.${result.extension}")
            val bytes = output.length()
            if (bytes <= 0L) {
                runCatching { output.delete() }
                return@withContext
            }
            runCatching { backup.delete() }
            if (!source.renameTo(backup)) {
                runCatching { output.delete() }
                return@withContext
            }
            if (!output.renameTo(source)) {
                runCatching { backup.renameTo(source) }
                runCatching { output.delete() }
                return@withContext
            }
            val updated = runCatching {
                downloadDao.updateRemuxedOutput(downloadId, newName, result.mimeType, result.category, bytes)
            }.getOrDefault(0)
            if (updated <= 0) {
                runCatching { source.delete() }
                runCatching { backup.renameTo(source) }
                return@withContext
            }
            aggregator.reportAbsolute(downloadId, bytes)
            runCatching { backup.delete() }
        }
    }
    private suspend fun finishVerifyAndPublish(
        downloadId: Long,
        token: String,
        appSettings: AppSettings,
        stopRequested: AtomicBoolean = AtomicBoolean(false),
        leaseLost: AtomicBoolean = AtomicBoolean(false),
        quotaExceeded: AtomicBoolean = AtomicBoolean(false),
        scheduleClosed: AtomicBoolean = AtomicBoolean(false),
        batteryLow: AtomicBoolean = AtomicBoolean(false),
        callerJob: Job? = null
    ): Result {
        if (leaseLost.get()) return Result.LOST_LEASE
        val preEntity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
        if (preEntity.ownerToken != null && preEntity.ownerToken != token) {
            leaseLost.set(true)
            return Result.LOST_LEASE
        }
        aggregator.finalizeAndRemove(downloadId)

        val entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
        if (entity.ownerToken != null && entity.ownerToken != token) {
            leaseLost.set(true)
            return Result.LOST_LEASE
        }
        if (entity.requestedAction == RequestedAction.CANCEL || entity.status == DownloadStatus.CANCELLED) {
            finishCancelled(downloadId, token)
            return Result.CANCELLED
        }

        val stagingFile = staging.stagingFile(downloadId)

        if (entity.totalBytes != null && stagingFile.length() != entity.totalBytes) {
            segmentDao.deleteForDownload(downloadId)
            staging.delete(downloadId)
            downloadDao.updateProgress(downloadId, 0L, token)
            fail(
                downloadId,
                AppError(ErrorClass.TRANSIENT, "size_mismatch", "Downloaded file size mismatch."),
                entity.retryCount,
                appSettings,
                token
            )
            return Result.FAILED
        }
        if (downloadDao.casActiveStage(
                id = downloadId,
                from = DownloadStatus.ACTIVE,
                to = DownloadStatus.VERIFYING,
                reason = PauseReason.NONE,
                token = token,
                now = System.currentTimeMillis()
            ) == 0
        ) {
            val currentOwner = downloadDao.getById(downloadId)?.ownerToken
            if (leaseLost.get() || (currentOwner != null && currentOwner != token)) {
                leaseLost.set(true)
                return Result.LOST_LEASE
            }
            return handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
        }
        var taggedTempFile: File? = null
        if (entity.expectedSha256.isNullOrBlank()) {
            val injectResult = audioTagInjector.injectIfEligible(
                stagingFile = stagingFile,
                primaryUrl = entity.url,
                finalUrl = entity.finalUrl,
                fileName = entity.fileName,
                mimeType = entity.mimeType,
                preserveOriginal = true
            )
            if (injectResult.injected) {
                taggedTempFile = injectResult.outputFile?.takeIf { it != stagingFile && it.exists() }
            }
        }
        val publishSourceFile = taggedTempFile ?: stagingFile
        val publishShouldContinue: () -> Boolean = {
            !stopRequested.get() && !leaseLost.get() && (callerJob?.isActive != false)
        }
        try {
            val expectedHash = entity.expectedSha256?.trim()?.takeIf { it.isNotEmpty() }
            val computedHash = if (expectedHash != null) {
                val actual = runCatching { verifier.hashOrNull(stagingFile, publishShouldContinue) }.getOrNull()
                if (!publishShouldContinue()) {
                    return if (leaseLost.get()) {
                        Result.LOST_LEASE
                    } else {
                        handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                    }
                }
                if (actual == null || !actual.equals(expectedHash, ignoreCase = true)) {
                    logEvent(downloadId, EventLogWriter.EventType.VERIFIED_FAIL)
                    val latestOwner = downloadDao.getById(downloadId)?.ownerToken
                    if (latestOwner != null && latestOwner != token) {
                        leaseLost.set(true)
                        return Result.LOST_LEASE
                    }
                    segmentDao.deleteForDownload(downloadId)
                    fail(
                        downloadId,
                        AppError(ErrorClass.PERMANENT, "hash_mismatch", "SHA-256 integrity check failed."),
                        entity.retryCount,
                        appSettings,
                        token
                    )
                    staging.delete(downloadId)
                    return Result.FAILED
                }
                logEvent(downloadId, EventLogWriter.EventType.VERIFIED_OK)
                actual
            } else {
                null
            }
            if (leaseLost.get()) return Result.LOST_LEASE
            if (!publishShouldContinue() || isStopPendingInDb(downloadId)) {
                return handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
            }

            val treeUri = entity.destinationTreeUri ?: appSettings.defaultDestinationTreeUri
            if (treeUri == null) {
                val latest = downloadDao.getById(downloadId)
                if (latest != null && latest.ownerToken != null && latest.ownerToken != token) {
                    leaseLost.set(true)
                    return Result.LOST_LEASE
                }
                if (latest == null || latest.requestedAction == RequestedAction.CANCEL || latest.status == DownloadStatus.CANCELLED) {
                    finishCancelled(downloadId, token)
                    return Result.CANCELLED
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (downloadDao.casActiveStage(
                            id = downloadId,
                            from = DownloadStatus.VERIFYING,
                            to = DownloadStatus.PUBLISHING,
                            reason = PauseReason.NONE,
                            token = token,
                            now = System.currentTimeMillis()
                        ) == 0
                    ) {
                        val currentOwner = downloadDao.getById(downloadId)?.ownerToken
                        if (leaseLost.get() || (currentOwner != null && currentOwner != token)) {
                            leaseLost.set(true)
                            return Result.LOST_LEASE
                        }
                        return handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                    }
                    downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.PUBLISHING, null, null)
                    return try {
                        val published = publisher.publishToPublicDownloads(
                            stagingFile = publishSourceFile,
                            desiredName = entity.fileName,
                            mimeType = entity.mimeType,
                            policy = appSettings.duplicateFilePolicy,
                            category = entity.category,
                            folderRoutingEnabled = appSettings.folderRoutingEnabled,
                            onTargetCreated = { createdUri ->
                                downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.PUBLISHING, createdUri, null)
                            },
                            onProgress = { copied, total ->
                                if (total > 0L) {
                                    aggregator.reportPublishProgress(downloadId, copied.toFloat() / total.toFloat())
                                }
                            },
                            shouldContinue = publishShouldContinue
                        )
                        when (published) {
                            is AppResult.Success -> {
                                val completed = markComplete(downloadId, token, published.value, computedHash)
                                if (completed) {
                                    staging.delete(downloadId)
                                    credentialStore.purge(downloadId)
                                    Result.COMPLETED
                                } else {
                                    publisher.cleanupInterrupted(published.value)
                                    downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.STAGED, null, null)
                                    val currentOwner = downloadDao.getById(downloadId)?.ownerToken
                                    if (leaseLost.get() || (currentOwner != null && currentOwner != token)) {
                                        leaseLost.set(true)
                                        Result.LOST_LEASE
                                    } else {
                                        handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                                    }
                                }
                            }
                            is AppResult.Failure -> {
                                downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.STAGED, null, null)
                                when {
                                    leaseLost.get() -> Result.LOST_LEASE
                                    published.error.code == "publish_aborted" ||
                                            !publishShouldContinue() ||
                                            isStopPendingInDb(downloadId) ->
                                        handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                                    else -> {
                                        fail(downloadId, published.error, entity.retryCount, appSettings, token)
                                        Result.FAILED
                                    }
                                }
                            }
                        }
                    } finally {
                        aggregator.clearPublishProgress(downloadId)
                    }
                }
                val finalPrivateUri = if (appSettings.folderRoutingEnabled) {
                    when (val moved = publishToPrivateStorage(publishSourceFile, entity, appSettings)) {
                        is AppResult.Success -> moved.value.toURIString()
                        is AppResult.Failure -> {
                            fail(downloadId, moved.error, entity.retryCount, appSettings, token)
                            return Result.FAILED
                        }
                    }
                } else {
                    if (taggedTempFile != null && taggedTempFile.exists() && taggedTempFile.length() > 0L) {
                        val expectedLen = taggedTempFile.length()
                        val backup = File(stagingFile.parentFile, "${stagingFile.name}.tag-backup")
                        runCatching { backup.delete() }
                        val movedToBackup = !stagingFile.exists() || stagingFile.renameTo(backup)
                        if (movedToBackup) {
                            val replaced = taggedTempFile.renameTo(stagingFile) || runCatching {
                                taggedTempFile.copyTo(stagingFile, overwrite = true)
                                stagingFile.exists() && stagingFile.length() == expectedLen
                            }.getOrDefault(false)
                            if (replaced) {
                                runCatching { backup.delete() }
                            } else {
                                runCatching { stagingFile.delete() }
                                if (backup.exists()) {
                                    runCatching { backup.renameTo(stagingFile) }
                                }
                            }
                        }
                    }
                    stagingFile.toURIString()
                }
                val completed = markComplete(downloadId, token, finalPrivateUri, computedHash)
                if (completed) {
                    if (appSettings.folderRoutingEnabled && publishSourceFile != stagingFile) {
                        staging.delete(downloadId)
                    }
                    credentialStore.purge(downloadId)
                    return Result.COMPLETED
                }
                val currentOwner = downloadDao.getById(downloadId)?.ownerToken
                if (leaseLost.get() || (currentOwner != null && currentOwner != token)) {
                    leaseLost.set(true)
                    return Result.LOST_LEASE
                }
                return handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
            }
            if (downloadDao.casActiveStage(
                    id = downloadId,
                    from = DownloadStatus.VERIFYING,
                    to = DownloadStatus.PUBLISHING,
                    reason = PauseReason.NONE,
                    token = token,
                    now = System.currentTimeMillis()
                ) == 0
            ) {
                val currentOwner = downloadDao.getById(downloadId)?.ownerToken
                if (leaseLost.get() || (currentOwner != null && currentOwner != token)) {
                    leaseLost.set(true)
                    return Result.LOST_LEASE
                }
                return handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
            }

            val reserve = publisher.reserve(
                treeUri = treeUri,
                desiredName = entity.fileName,
                mimeType = entity.mimeType,
                policy = appSettings.duplicateFilePolicy,
                category = entity.category,
                folderRoutingEnabled = appSettings.folderRoutingEnabled
            )
            if (reserve is AppResult.Failure) {
                fail(downloadId, reserve.error, entity.retryCount, appSettings, token)
                return Result.FAILED
            }
            val plan = (reserve as AppResult.Success).value
            downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.PUBLISHING, plan.targetUri, plan.tempName)

            val preCommit = downloadDao.getById(downloadId)
            if (preCommit == null ||
                preCommit.ownerToken != token ||
                preCommit.status != DownloadStatus.PUBLISHING ||
                preCommit.requestedAction == RequestedAction.CANCEL ||
                preCommit.requestedAction == RequestedAction.PAUSE ||
                !publishShouldContinue()
            ) {
                publisher.cleanupInterrupted(plan.targetUri)
                downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.STAGED, null, null)
                return if (leaseLost.get() || (preCommit != null && preCommit.ownerToken != null && preCommit.ownerToken != token)) {
                    leaseLost.set(true)
                    Result.LOST_LEASE
                } else {
                    handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                }
            }
            return try {
                val commit = publisher.commit(
                    stagingFile = publishSourceFile,
                    plan = plan,
                    treeUri = treeUri,
                    onProgress = { copied, total ->
                        if (total > 0L) {
                            aggregator.reportPublishProgress(downloadId, copied.toFloat() / total.toFloat())
                        }
                    },
                    shouldContinue = publishShouldContinue
                )
                when (commit) {
                    is AppResult.Success -> {
                        val completed = markComplete(downloadId, token, commit.value, computedHash)
                        if (completed) {
                            staging.delete(downloadId)
                            credentialStore.purge(downloadId)
                            Result.COMPLETED
                        } else {
                            publisher.cleanupInterrupted(commit.value)
                            downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.STAGED, null, null)
                            val currentOwner = downloadDao.getById(downloadId)?.ownerToken
                            if (leaseLost.get() || (currentOwner != null && currentOwner != token)) {
                                leaseLost.set(true)
                                Result.LOST_LEASE
                            } else {
                                handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                            }
                        }
                    }
                    is AppResult.Failure -> {
                        publisher.cleanupInterrupted(plan.targetUri)
                        downloadDao.updateFinalizationForLease(downloadId, token, FinalizationState.STAGED, null, null)
                        when {
                            leaseLost.get() -> Result.LOST_LEASE
                            commit.error.code == "publish_aborted" ||
                                    !publishShouldContinue() ||
                                    isStopPendingInDb(downloadId) ->
                                handlePauseCommand(downloadId, token, quotaExceeded.get(), scheduleClosed.get(), batteryLow.get())
                            else -> {
                                fail(downloadId, commit.error, entity.retryCount, appSettings, token)
                                Result.FAILED
                            }
                        }
                    }
                }
            } finally {
                aggregator.clearPublishProgress(downloadId)
            }
        } finally {
            taggedTempFile?.let { runCatching { it.delete() } }
        }
    }

    private fun publishToPrivateStorage(
        stagingFile: File,
        entity: DownloadEntity,
        appSettings: AppSettings
    ): AppResult<File> {
        val targetDir = staging.privateCompletedDirectory(entity.category, appSettings.folderRoutingEnabled)
        val safeName = FileNameSanitizer.sanitize(entity.fileName)
        val targetFile = resolvePrivateTargetFile(targetDir, safeName, appSettings.duplicateFilePolicy)
            ?: return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "name_skip", "A file with this name already exists.")
            )
        var backupFile: File? = null
        val tempFile = File(targetDir, ".udm_tmp_${System.currentTimeMillis()}_${targetFile.name}")
        return try {
            val needBackup = targetFile.exists() && appSettings.duplicateFilePolicy == DuplicatePolicy.OVERWRITE
            if (needBackup) {
                val bak = File(targetDir, ".udm_bak_${System.currentTimeMillis()}_${targetFile.name}")
                runCatching { bak.delete() }
                if (targetFile.renameTo(bak)) {
                    backupFile = bak
                } else {
                    return AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "commit_failed", "Could not finish saving the file.")
                    )
                }
            }
            if (stagingFile.renameTo(targetFile)) {
                backupFile?.let { runCatching { it.delete() } }
                return AppResult.Success(targetFile)
            }
            runCatching { tempFile.delete() }
            FileInputStream(stagingFile).channel.use { src ->
                FileOutputStream(tempFile).channel.use { dst ->
                    val size = src.size()
                    var pos = 0L
                    while (pos < size) {
                        val n = src.transferTo(pos, size - pos, dst)
                        if (n <= 0L) break
                        pos += n
                    }
                    if (pos != size) {
                        throw IOException("Incomplete private storage transfer: $pos/$size")
                    }
                    dst.force(false)
                }
            }
            if (!tempFile.renameTo(targetFile)) {
                throw IOException("Could not move private staging copy into place")
            }
            backupFile?.let { runCatching { it.delete() } }
            runCatching { stagingFile.delete() }
            AppResult.Success(targetFile)
        } catch (_: Throwable) {
            runCatching { tempFile.delete() }
            if (backupFile != null && backupFile.exists()) {
                runCatching { targetFile.delete() }
                runCatching { backupFile.renameTo(targetFile) }
            } else {
                runCatching { targetFile.delete() }
            }
            AppResult.Failure(
                AppError(ErrorClass.STORAGE, "commit_failed", "Could not finish saving the file.")
            )
        }
    }

    private fun resolvePrivateTargetFile(dir: File, safeName: String, policy: DuplicatePolicy): File? {
        val baseDir = dir.canonicalFile
        val initial = File(baseDir, safeName).canonicalFile
        if (initial.parentFile != baseDir) return null
        if (!initial.exists()) return initial
        return when (policy) {
            DuplicatePolicy.OVERWRITE -> initial
            DuplicatePolicy.SKIP -> null
            DuplicatePolicy.SUFFIX -> {
                var idx = 1
                while (idx < 999) {
                    val candidate = File(baseDir, FileNameSanitizer.withSuffix(safeName, idx)).canonicalFile
                    if (candidate.parentFile == baseDir && !candidate.exists()) return candidate
                    idx++
                }
                File(baseDir, FileNameSanitizer.withSuffix(safeName, 999)).canonicalFile
            }
        }
    }

    private suspend fun markComplete(downloadId: Long, token: String, uri: String, actualSha256: String?): Boolean {
        val applied = downloadDao.casToCompletedPublishedForLease(
            id = downloadId,
            token = token,
            finishedAt = System.currentTimeMillis(),
            actualSha256 = actualSha256,
            publishTargetUri = uri
        )
        if (applied > 0) {
            segmentDao.deleteForDownload(downloadId)
            logEvent(downloadId, EventLogWriter.EventType.COMPLETED)
            notifyCompletionAlert()
            return true
        }
        return false
    }

    private suspend fun notifyCompletionAlert() {
        val remaining = runCatching { downloadDao.pendingQueueCount() }.getOrDefault(0)
        if (remaining == 0) {
            completionAlertPlayer.onQueueCompleted()
        } else {
            completionAlertPlayer.onSingleDownloadCompleted()
        }
    }

    private fun peekCommand(entity: DownloadEntity): RequestedAction? =
        entity.requestedAction.takeIf { it != RequestedAction.NONE }

    private suspend fun handlePauseCommand(
        downloadId: Long,
        token: String,
        pausedByQuota: Boolean = false,
        pausedBySchedule: Boolean = false,
        pausedByBattery: Boolean = false
    ): Result {
        val entity = downloadDao.getById(downloadId) ?: return Result.SKIPPED
        if (entity.ownerToken != null && entity.ownerToken != token) {
            return Result.LOST_LEASE
        }
        return when {
            entity.requestedAction == RequestedAction.CANCEL || entity.status == DownloadStatus.CANCELLED -> {
                finishCancelled(downloadId, token)
                Result.CANCELLED
            }
            entity.requestedAction == RequestedAction.PAUSE -> {
                val reason = if (entity.pauseReason == PauseReason.SCHEDULE_WINDOW) {
                    PauseReason.SCHEDULE_WINDOW
                } else {
                    PauseReason.USER
                }
                pauseFrom(downloadId, entity.status, reason, token)
                Result.PAUSED
            }
            pausedByQuota || dataQuotaManager.isExceededForCurrentNetwork() -> {
                pauseFrom(downloadId, entity.status, PauseReason.QUOTA_EXCEEDED, token)
                logEvent(downloadId, EventLogWriter.EventType.QUOTA_DEFERRED)
                Result.PAUSED
            }
            !entity.manualOverride && (pausedBySchedule || !smartScheduleController.isAllowedNow()) -> {
                pauseFrom(downloadId, entity.status, PauseReason.SCHEDULE_WINDOW, token)
                Result.PAUSED
            }
            pausedByBattery || batteryGuard.belowThreshold.value -> {
                pauseFrom(downloadId, entity.status, PauseReason.BATTERY, token)
                Result.PAUSED
            }
            else -> {
                pauseFrom(downloadId, entity.status, PauseReason.USER, token)
                Result.PAUSED
            }
        }
    }

    private suspend fun pauseFrom(downloadId: Long, currentStatus: DownloadStatus, reason: PauseReason, token: String) {
        val latest = downloadDao.getById(downloadId)
        if (latest != null && latest.ownerToken != null && latest.ownerToken != token) {
            return
        }
        aggregator.finalizeAndRemove(downloadId)
        if (latest != null) {
            if (latest.requestedAction == RequestedAction.CANCEL || latest.status == DownloadStatus.CANCELLED) {
                finishCancelled(downloadId, token)
                return
            }
            if (!latest.status.isTerminal && latest.status != DownloadStatus.PAUSED) {
                val updated = downloadDao.casStatusForLease(downloadId, latest.status, DownloadStatus.PAUSED, reason, token)
                if (updated == 0) {
                    downloadDao.casStatusForLease(downloadId, currentStatus, DownloadStatus.PAUSED, reason, token)
                }
            }
        }
        downloadDao.clearHandledAction(downloadId, RequestedAction.PAUSE)
        logEvent(downloadId, EventLogWriter.EventType.PAUSED)
    }

    private suspend fun finishCancelled(downloadId: Long, token: String) {
        val latest = downloadDao.getById(downloadId)
        if (latest != null && latest.ownerToken != null && latest.ownerToken != token) {
            return
        }
        val applied = downloadDao.casToFailedForLease(
            downloadId, token, DownloadStatus.CANCELLED, null, null,
            System.currentTimeMillis(), 0, null
        )
        if (applied > 0 || latest == null || latest.status == DownloadStatus.CANCELLED) {
            aggregator.finalizeAndRemove(downloadId)
            segmentDao.deleteForDownload(downloadId)
            torrentDao.getByDownloadId(downloadId)?.let { task ->
                torrentSessionManager.removeHandle(task.infoHash)
                torrentSessionManager.clearLiveState(downloadId)
                torrentDao.updatePhase(downloadId, TorrentPhase.CANCELLED.name, System.currentTimeMillis())
            }
            staging.delete(downloadId)
            staging.deleteTorrentMeta(downloadId)
            credentialStore.purge(downloadId)
            downloadDao.clearHandledAction(downloadId, RequestedAction.CANCEL)
            logEvent(downloadId, EventLogWriter.EventType.CANCELLED)
        }
    }

    private suspend fun fail(downloadId: Long, error: AppError, attempt: Int, appSettings: AppSettings, token: String) {
        val latest = downloadDao.getById(downloadId)
        if (latest != null && latest.ownerToken != null && latest.ownerToken != token) {
            return
        }
        aggregator.finalizeAndRemove(downloadId)
        val policy = RetryPolicy(appSettings.retryMaxAttempts, appSettings.retryBackoffBaseSeconds)
        val willRetry = policy.isRetryable(error.errorClass, attempt)
        val delayMillis = if (willRetry) policy.nextDelayMillis(attempt) else 0L
        val nextRetryAt = if (willRetry) System.currentTimeMillis() + delayMillis else null
        val targetStatus = if (willRetry) DownloadStatus.QUEUED else DownloadStatus.FAILED
        val applied = downloadDao.casToFailedForLease(
            downloadId, token, targetStatus, error.code, error.errorClass,
            if (willRetry) null else System.currentTimeMillis(),
            if (willRetry) attempt + 1 else attempt, nextRetryAt
        )
        if (applied == 0) return
        if (!willRetry) {
            credentialStore.purge(downloadId)
        } else if (delayMillis > 0L) {
            val work = OneTimeWorkRequestBuilder<DeferredQueueWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                "tylos_retry_$downloadId",
                ExistingWorkPolicy.REPLACE,
                work
            )
        }
        logEvent(
            downloadId,
            if (willRetry) EventLogWriter.EventType.RETRIED else EventLogWriter.EventType.FAILED,
            statusCode = error.httpStatus,
            errorClass = error.errorClass
        )
    }

    private suspend fun probe(
        entity: DownloadEntity,
        appSettings: AppSettings,
        clientOverride: OkHttpClient? = null
    ): AppResult<DownloadEntity> {
        val headers = buildHeaders(entity.id, entity.url)
        return when (val result = prober.probe(entity.url, entity.allowInsecureHttp, headers, entity.id, clientOverride)) {
            is AppResult.Failure -> result
            is AppResult.Success -> {
                val latest = downloadDao.getById(entity.id)
                if (latest == null ||
                    latest.status == DownloadStatus.PAUSED ||
                    latest.status == DownloadStatus.CANCELLED ||
                    latest.requestedAction == RequestedAction.PAUSE ||
                    latest.requestedAction == RequestedAction.CANCEL
                ) {
                    return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "probe_aborted", "Probe aborted"))
                }
                val p = result.value
                val resolution = FileNameCoordinator.resolveWithOrigin(
                    initName = entity.fileName,
                    probedName = p.fileName,
                    mimeType = p.mimeType,
                    sourceUrl = p.finalUrl
                )
                val resolvedCategory = CapabilityProber.classifyCategory(resolution.fileName, p.mimeType)
                val finalFileName = if (resolution.upgradedFromGeneric &&
                    appSettings.autoRenameEnabled &&
                    appSettings.autoRenamePattern.trim() != SmartAutoRenamer.DEFAULT_PATTERN
                ) {
                    val seq = settings.incrementAutoRenameCounter()
                    SmartAutoRenamer.applyPattern(
                        originalFileName = resolution.fileName,
                        sourceUrl = p.finalUrl,
                        pattern = appSettings.autoRenamePattern,
                        sequenceNumber = seq,
                        calendarSystem = appSettings.calendarSystem,
                        category = resolvedCategory,
                        locale = ContextLocale.of(appContext)
                    )
                } else {
                    resolution.fileName
                }

                downloadDao.applyProbeResult(
                    id = entity.id,
                    totalBytes = p.totalBytes,
                    mimeType = p.mimeType,
                    fileName = finalFileName,
                    finalUrl = p.finalUrl,
                    supportsRange = p.supportsRange,
                    validatorType = p.validatorType,
                    eTag = p.eTag,
                    lastModified = p.lastModified,
                    normalizedKey = p.normalizedKey(entity.host, entity.path),
                    category = resolvedCategory
                )
                AppResult.Success(downloadDao.getById(entity.id)!!)
            }
        }
    }

    private suspend fun buildHeaders(downloadId: Long, requestUrl: String): Map<String, String> =
        headerProvider.headersFor(downloadId, requestUrl)

    private suspend fun logEvent(
        downloadId: Long,
        event: EventLogWriter.EventType,
        statusCode: Int? = null,
        errorClass: ErrorClass? = null
    ) {
        // Event logging removed to eliminate unnecessary Room write overhead.
    }

    private suspend fun logRaw(downloadId: Long, type: String, httpStatus: Int?, code: String?) {
        // Event logging removed to eliminate unnecessary Room write overhead.
    }
}

private fun File.toURIString(): String = toURI().toString()

object FileNameCoordinator {
    data class Resolution(val fileName: String, val upgradedFromGeneric: Boolean)

    fun resolve(
        initName: String,
        probedName: String,
        mimeType: String? = null,
        sourceUrl: String = ""
    ): String = resolveWithOrigin(initName, probedName, mimeType, sourceUrl).fileName

    fun resolveWithOrigin(
        initName: String,
        probedName: String,
        mimeType: String? = null,
        sourceUrl: String = ""
    ): Resolution {
        val initFallback = initName.isBlank() ||
                SmartAutoRenamer.isGenericName(initName) ||
                initName.contains("_download.", ignoreCase = true) ||
                initName.endsWith("_download", ignoreCase = true)
        val probedSpecific = probedName.isNotBlank() && !SmartAutoRenamer.isGenericName(probedName)

        return when {
            initFallback && probedSpecific ->
                Resolution(SmartAutoRenamer.repairName(probedName, sourceUrl, mimeType), upgradedFromGeneric = true)
            !initFallback ->
                Resolution(SmartAutoRenamer.repairName(initName, sourceUrl, mimeType), upgradedFromGeneric = false)
            probedName.isNotBlank() ->
                Resolution(SmartAutoRenamer.repairName(probedName, sourceUrl, mimeType), upgradedFromGeneric = false)
            else ->
                Resolution(SmartAutoRenamer.repairName(initName, sourceUrl, mimeType), upgradedFromGeneric = false)
        }
    }
}

@Singleton
class StartupReconciler @Inject constructor(
    private val downloadDao: DownloadDao,
    private val segmentDao: SegmentDao,
    private val torrentDao: TorrentDao,
    private val requestContextDao: RequestContextDao,
    private val staging: StagingManager,
    private val publisher: Publisher
) {
    companion object {
        private const val TAG = "Reconciler"
        private const val ORPHAN_GRACE_MS = 60_000L
    }

    @Volatile
    private var coldStartReconciled = false

    suspend fun reconcile() {
        val now = System.currentTimeMillis()
        val isColdStart = !coldStartReconciled
        coldStartReconciled = true
        val staleBefore = if (isColdStart) now + 1_000L else now - DownloadEngine.LEASE_STALE_MILLIS

        requestContextDao.purgeOrphans()

        downloadDao.findStaleActive(staleBefore).forEach { entity ->
            val torrentTask = torrentDao.getByDownloadId(entity.id)
            val actualBytes = if (torrentTask != null) {
                entity.downloadedBytes
            } else {
                val segments = segmentDao.getForDownload(entity.id)
                if (segments.isNotEmpty()) {
                    segments.sumOf { (it.currentByte - it.startByte).coerceIn(0L, it.endByte - it.startByte + 1) }
                } else {
                    staging.existingBytes(entity.id)
                }
            }
            entity.ownerToken?.let { downloadDao.updateProgress(entity.id, actualBytes, it) }
            val paused = downloadDao.casStatusIfTokenMatches(
                entity.id, DownloadStatus.ACTIVE, DownloadStatus.PAUSED, PauseReason.SYSTEM, entity.ownerToken
            )
            if (paused > 0) {
                if (torrentTask != null) {
                    torrentDao.updatePhase(entity.id, TorrentPhase.PAUSED.name, now)
                }
                RedactingLogger.d(TAG, "Recovered stale ACTIVE download ${entity.id}")
            }
        }
        downloadDao.findStaleVerifying(staleBefore).forEach { entity ->
            val paused = downloadDao.casStatusIfTokenMatches(
                entity.id, DownloadStatus.VERIFYING, DownloadStatus.PAUSED, PauseReason.SYSTEM, entity.ownerToken
            )
            if (paused > 0) {
                RedactingLogger.d(TAG, "Recovered stale VERIFYING download ${entity.id}")
            }
        }
        downloadDao.findStalePublishing(staleBefore).forEach { entity ->
            if (entity.status == DownloadStatus.PUBLISHING) {
                val paused = downloadDao.casStatusIfTokenMatches(
                    entity.id, DownloadStatus.PUBLISHING, DownloadStatus.PAUSED, PauseReason.SYSTEM, entity.ownerToken
                )
                if (paused > 0) {
                    publisher.cleanupInterrupted(entity.publishTargetUri)
                    downloadDao.updateFinalization(entity.id, FinalizationState.STAGED, null, null)
                    RedactingLogger.d(TAG, "Recovered stale PUBLISHING download ${entity.id}")
                }
            } else if (entity.finalizationState == FinalizationState.PUBLISHING &&
                !entity.status.isTerminal &&
                entity.status != DownloadStatus.ACTIVE &&
                entity.status != DownloadStatus.VERIFYING
            ) {
                publisher.cleanupInterrupted(entity.publishTargetUri)
                downloadDao.updateFinalization(entity.id, FinalizationState.STAGED, null, null)
                RedactingLogger.d(TAG, "Cleaned stale PUBLISHING finalization for ${entity.id} (status=${entity.status})")
            }
        }

        val liveIds = downloadDao.allIds().toSet()
        val remuxArtifacts = staging.stagingFile(0L).parentFile
            ?.listFiles()
            ?.filter { it.name.endsWith(".remux.tmp") || it.name.endsWith(".ts-backup") }
            .orEmpty()
        val remuxIds = LinkedHashSet<Long>()
        remuxArtifacts.forEach { file ->
            val id = file.name.substringBefore(".part").toLongOrNull()
            if (id == null || id !in liveIds) {
                runCatching { file.delete() }
            } else {
                remuxIds.add(id)
            }
        }
        remuxIds.forEach { id ->
            val row = downloadDao.getById(id)
            if (row != null && (
                        row.status == DownloadStatus.ACTIVE ||
                                row.status == DownloadStatus.VERIFYING ||
                                row.status == DownloadStatus.PUBLISHING
                        )
            ) {
                return@forEach
            }
            val source = staging.stagingFile(id)
            val temp = File(source.parentFile, "${source.name}.remux.tmp")
            val backup = File(source.parentFile, "${source.name}.ts-backup")
            val ext = row?.fileName?.substringAfterLast('.', "").orEmpty()
            val rowIsRemuxed = ext.equals("mp4", ignoreCase = true) || ext.equals("m4a", ignoreCase = true)
            runCatching { temp.delete() }
            if (backup.exists()) {
                if (rowIsRemuxed && source.exists()) {
                    runCatching { backup.delete() }
                } else {
                    if (source.exists()) runCatching { source.delete() }
                    runCatching { backup.renameTo(source) }
                }
            }
        }

        staging.listStagedFiles(liveIds).forEach { info ->
            if (info.isOrphan) {
                val recentlyModified = !isColdStart && (now - info.file.lastModified()) < ORPHAN_GRACE_MS
                if (!recentlyModified && downloadDao.getById(info.downloadId) == null) {
                    if (info.file.delete()) {
                        RedactingLogger.d(TAG, "Deleted orphan staging file ${info.file.name}")
                    }
                }
            } else {
                val row = downloadDao.getById(info.downloadId)
                val shouldCleanCompleted = row != null &&
                        row.status == DownloadStatus.COMPLETED &&
                        !row.publishTargetUri.isNullOrBlank() &&
                        row.publishTargetUri != info.file.toURI().toString()
                val shouldCleanCancelled = row != null && row.status == DownloadStatus.CANCELLED
                if (shouldCleanCompleted || shouldCleanCancelled) {
                    staging.delete(info.downloadId)
                    RedactingLogger.d(TAG, "Cleaned leftover staging file ${info.file.name} (${row?.status})")
                }
            }
        }

        staging.listOrphanHlsArtifacts(liveIds).forEach { artifact ->
            if (artifact.deleteRecursively()) RedactingLogger.d(TAG, "Deleted orphan HLS artifact ${artifact.name}")
        }
        val activeIds = downloadDao.activeTransferIds().toSet()
        staging.listStaleHlsTempDirs(activeIds).forEach { dir ->
            if (dir.deleteRecursively()) RedactingLogger.d(TAG, "Cleaned stale HLS temp dir ${dir.name}")
        }
        staging.listOrphanTorrentDirs(liveIds).forEach { dir ->
            if (dir.deleteRecursively()) RedactingLogger.d(TAG, "Deleted orphan torrent staging dir ${dir.name}")
        }
    }
}