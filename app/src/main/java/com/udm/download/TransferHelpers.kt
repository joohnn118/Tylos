package com.udm.download

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.udm.common.*
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import com.udm.data.*
import com.udm.network.ConnectivityObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

class TokenBucket(@Volatile var bytesPerSecond: Long) {
    private val mutex = Mutex()
    private var available: Double = 0.0
    private var lastRefill: Long = System.nanoTime()

    suspend fun acquire(bytes: Int) {
        if (bytes <= 0) return
        var remaining = bytes.toLong()
        while (remaining > 0L) {
            val rate = bytesPerSecond
            if (rate <= 0L) return
            val chunk = minOf(remaining, rate)
            val waitMillis = mutex.withLock {
                refillLocked(rate)
                if (available >= chunk) {
                    available -= chunk
                    0L
                } else {
                    (((chunk - available) / rate) * 1000.0).toLong().coerceAtLeast(1L)
                }
            }
            if (waitMillis == 0L) {
                remaining -= chunk
            } else {
                delay(waitMillis)
            }
        }
    }

    private fun refillLocked(rate: Long) {
        val now = System.nanoTime()
        val elapsedSeconds = (now - lastRefill) / 1_000_000_000.0
        lastRefill = now
        available = (available + elapsedSeconds * rate).coerceAtMost(rate.toDouble())
    }
}

@Singleton
class GlobalRateLimiter @Inject constructor(
    private val settings: SettingsDataStore,
    dispatchers: AppDispatchers
) {
    val bucket = TokenBucket(0L)
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)

    init {
        scope.launch {
            settings.settings.collect { s ->
                bucket.bytesPerSecond = s.globalSpeedLimitBytesPerSec
            }
        }
    }
}

@Singleton
class DataQuotaManager @Inject constructor(
    private val settings: SettingsDataStore,
    private val connectivity: ConnectivityObserver,
    private val downloadDao: DownloadDao,
    private val activeCalls: ActiveTransferRegistry,
    private val hostLauncher: HostLauncherRegistry,
    dispatchers: AppDispatchers
) {
    data class UsageSnapshot(
        val wifiUsedBytes: Long = 0L,
        val cellularUsedBytes: Long = 0L,
        val activeNetworkType: NetworkType = NetworkType.NONE
    )

    private data class QuotaConfig(
        val wifiCapEnabled: Boolean,
        val wifiCapBytes: Long,
        val cellularCapEnabled: Boolean,
        val cellularCapBytes: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val initMutex = Mutex()
    private val persistMutex = Mutex()
    private val enforceMutex = Mutex()

    @Volatile private var initialized = false
    @Volatile private var wifiCapEnabled = false
    @Volatile private var wifiCapBytes = AppSettings.DEFAULT_WIFI_CAP_BYTES
    @Volatile private var cellularCapEnabled = false
    @Volatile private var cellularCapBytes = AppSettings.DEFAULT_CELLULAR_CAP_BYTES
    @Volatile private var activeNetworkType: NetworkType = NetworkType.NONE

    private val wifiUsed = AtomicLong(0L)
    private val cellularUsed = AtomicLong(0L)
    private val lastFlushedWifi = AtomicLong(0L)
    private val lastFlushedCellular = AtomicLong(0L)
    private val lastFlushTimeMs = AtomicLong(0L)
    private val lastSnapshotEmitElapsedMs = AtomicLong(0L)
    private val flushScheduled = AtomicBoolean(false)

    private val _usage = MutableStateFlow(UsageSnapshot())
    val usage: StateFlow<UsageSnapshot> = _usage.asStateFlow()

    private val _quotaExceededSignal = MutableSharedFlow<NetworkType>(extraBufferCapacity = 8)
    val quotaExceededSignal: SharedFlow<NetworkType> = _quotaExceededSignal.asSharedFlow()

    init {
        activeNetworkType = connectivity.current().type
        emitSnapshot()

        scope.launch {
            ensureInitialized()
            settings.settings
                .map { QuotaConfig(it.wifiCapEnabled, it.wifiCapBytes, it.cellularCapEnabled, it.cellularCapBytes) }
                .distinctUntilChanged()
                .collect { cfg ->
                    wifiCapEnabled = cfg.wifiCapEnabled
                    wifiCapBytes = cfg.wifiCapBytes
                    cellularCapEnabled = cfg.cellularCapEnabled
                    cellularCapBytes = cfg.cellularCapBytes
                    evaluateCurrentNetworkPolicy(allowAutoResume = false)
                }
        }

        scope.launch {
            ensureInitialized()
            connectivity.observe().collect { snap ->
                val previous = activeNetworkType
                activeNetworkType = if (snap.isConnected) snap.type else NetworkType.NONE
                emitSnapshot()
                if (snap.isConnected && activeNetworkType != previous) {
                    evaluateCurrentNetworkPolicy(allowAutoResume = true)
                }
            }
        }
    }

    suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            val s = settings.settings.first()
            wifiCapEnabled = s.wifiCapEnabled
            wifiCapBytes = s.wifiCapBytes
            cellularCapEnabled = s.cellularCapEnabled
            cellularCapBytes = s.cellularCapBytes
            wifiUsed.set(s.wifiUsedBytes.coerceAtLeast(0L))
            cellularUsed.set(s.cellularUsedBytes.coerceAtLeast(0L))
            lastFlushedWifi.set(wifiUsed.get())
            lastFlushedCellular.set(cellularUsed.get())
            activeNetworkType = connectivity.current().type
            initialized = true
            emitSnapshot()
        }
    }

    fun isExceeded(type: NetworkType): Boolean = when (type) {
        NetworkType.WIFI -> wifiCapEnabled && wifiCapBytes > 0L && wifiUsed.get() >= wifiCapBytes
        NetworkType.CELLULAR -> cellularCapEnabled && cellularCapBytes > 0L && cellularUsed.get() >= cellularCapBytes
        else -> false
    }

    fun isExceededForCurrentNetwork(): Boolean {
        val current = connectivity.current()
        if (current.isConnected) {
            activeNetworkType = current.type
        }
        return isExceeded(activeNetworkType)
    }

    /**
     * Accounts bytes transferred on the active network bucket in RAM with throttled disk flush.
     * Returns false immediately once the active network reaches or exceeds its configured cap.
     */
    fun recordBytes(bytes: Int): Boolean {
        if (bytes <= 0) return !isExceeded(activeNetworkType)
        val net = activeNetworkType
        val exceeded = when (net) {
            NetworkType.WIFI -> {
                val total = wifiUsed.addAndGet(bytes.toLong())
                wifiCapEnabled && wifiCapBytes > 0L && total >= wifiCapBytes
            }
            NetworkType.CELLULAR -> {
                val total = cellularUsed.addAndGet(bytes.toLong())
                cellularCapEnabled && cellularCapBytes > 0L && total >= cellularCapBytes
            }
            else -> false
        }

        if (exceeded) {
            emitSnapshot(force = true)
            _quotaExceededSignal.tryEmit(net)
            scope.launch {
                flushNow()
                enforceQuotaExceeded(net)
            }
            return false
        }

        emitSnapshot(force = false)
        maybeScheduleFlush()
        return true
    }

    suspend fun flushNow() {
        if (!initialized) return
        persistMutex.withLock {
            val w = wifiUsed.get()
            val c = cellularUsed.get()
            if (w != lastFlushedWifi.get() || c != lastFlushedCellular.get()) {
                runCatching {
                    settings.setDataCapUsage(wifiUsedBytes = w, cellularUsedBytes = c)
                    lastFlushedWifi.set(w)
                    lastFlushedCellular.set(c)
                    lastFlushTimeMs.set(System.currentTimeMillis())
                }
            }
        }
    }

    suspend fun setWifiCapEnabled(enabled: Boolean) {
        ensureInitialized()
        wifiCapEnabled = enabled
        settings.setWifiCapEnabled(enabled)
        evaluateCurrentNetworkPolicy(allowAutoResume = !enabled)
    }

    suspend fun setWifiCapBytes(capBytes: Long) {
        ensureInitialized()
        val safe = capBytes.coerceAtLeast(0L)
        wifiCapBytes = safe
        settings.setWifiCapBytes(safe)
        evaluateCurrentNetworkPolicy(allowAutoResume = true)
    }

    suspend fun resetWifiUsed() {
        ensureInitialized()
        persistMutex.withLock {
            wifiUsed.set(0L)
            lastFlushedWifi.set(0L)
            settings.setDataCapUsage(wifiUsedBytes = 0L, cellularUsedBytes = cellularUsed.get())
        }
        emitSnapshot()
        evaluateCurrentNetworkPolicy(allowAutoResume = true)
    }

    suspend fun setCellularCapEnabled(enabled: Boolean) {
        ensureInitialized()
        cellularCapEnabled = enabled
        settings.setCellularCapEnabled(enabled)
        evaluateCurrentNetworkPolicy(allowAutoResume = !enabled)
    }

    suspend fun setCellularCapBytes(capBytes: Long) {
        ensureInitialized()
        val safe = capBytes.coerceAtLeast(0L)
        cellularCapBytes = safe
        settings.setCellularCapBytes(safe)
        evaluateCurrentNetworkPolicy(allowAutoResume = true)
    }

    suspend fun resetCellularUsed() {
        ensureInitialized()
        persistMutex.withLock {
            cellularUsed.set(0L)
            lastFlushedCellular.set(0L)
            settings.setDataCapUsage(wifiUsedBytes = wifiUsed.get(), cellularUsedBytes = 0L)
        }
        emitSnapshot()
        evaluateCurrentNetworkPolicy(allowAutoResume = true)
    }

    private suspend fun evaluateCurrentNetworkPolicy(allowAutoResume: Boolean) {
        val snap = connectivity.current()
        if (!snap.isConnected) return
        activeNetworkType = snap.type
        emitSnapshot()

        if (isExceeded(snap.type)) {
            _quotaExceededSignal.tryEmit(snap.type)
            enforceQuotaExceeded(snap.type)
        } else if (allowAutoResume) {
            val s = settings.settings.first()
            if (connectivity.isAllowedByPolicy(s.wifiOnlyEnabled)) {
                val resumed = downloadDao.resumePausedByReason(PauseReason.QUOTA_EXCEEDED)
                if (resumed > 0) {
                    hostLauncher.ensureHostRunning()
                }
            }
        }
    }

    private suspend fun enforceQuotaExceeded(networkType: NetworkType) = enforceMutex.withLock {
        if (!isExceeded(networkType)) return
        downloadDao.pauseAllQueuedWithReason(PauseReason.QUOTA_EXCEEDED)
        downloadDao.activeTransferIds().forEach { id ->
            activeCalls.cancelAll(id)
        }
    }

    private fun maybeScheduleFlush() {
        val now = System.currentTimeMillis()
        val deltaW = abs(wifiUsed.get() - lastFlushedWifi.get())
        val deltaC = abs(cellularUsed.get() - lastFlushedCellular.get())
        val shouldFlush = (deltaW + deltaC) >= FLUSH_THRESHOLD_BYTES ||
                (now - lastFlushTimeMs.get()) >= FLUSH_INTERVAL_MS
        if (shouldFlush && flushScheduled.compareAndSet(false, true)) {
            scope.launch {
                try {
                    flushNow()
                } finally {
                    flushScheduled.set(false)
                }
            }
        }
    }
    private fun emitSnapshot(force: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            val prev = lastSnapshotEmitElapsedMs.get()
            if (now - prev < SNAPSHOT_EMIT_INTERVAL_MS || !lastSnapshotEmitElapsedMs.compareAndSet(prev, now)) {
                return
            }
        } else {
            lastSnapshotEmitElapsedMs.set(now)
        }
        _usage.value = UsageSnapshot(
            wifiUsedBytes = wifiUsed.get(),
            cellularUsedBytes = cellularUsed.get(),
            activeNetworkType = activeNetworkType
        )
    }

    private companion object {
        const val FLUSH_THRESHOLD_BYTES = 512L * 1024L
        const val FLUSH_INTERVAL_MS = 2_000L
        const val SNAPSHOT_EMIT_INTERVAL_MS = 500L
    }
}

class RetryPolicy(
    private val maxAttempts: Int,
    private val baseSeconds: Int
) {
    fun isRetryable(errorClass: ErrorClass, attempt: Int): Boolean {
        if (maxAttempts == 0) return false
        if (maxAttempts > 0 && attempt >= maxAttempts) return false
        return errorClass == ErrorClass.TRANSIENT
    }

    fun nextDelayMillis(attempt: Int): Long {
        val factor = 2.0.pow(attempt.coerceAtLeast(0).coerceAtMost(8)).toLong()
        return min(baseSeconds.coerceAtLeast(1) * 1000L * factor, 30 * 60 * 1000L)
    }
}
@Singleton
class ProgressAggregator @Inject constructor(
    private val checkpointDao: CheckpointDao,
    private val analyticsDao: AnalyticsDao,
    dispatchers: AppDispatchers
) {
    private class ActiveTracker(
        val token: String,
        val bytes: AtomicLong,
        @Volatile var baseBytes: Long,
        var lastUiBytes: Long,
        var lastUiElapsedMs: Long,
        var prevUiDelta: Long,
        var prevUiElapsedMs: Long,
        var lastAnalyticsBytes: Long,
        var lastAnalyticsTimeMs: Long,
        var lastCheckpointedBytes: Long,
        val networkType: NetworkType
    )

    private val trackers = ConcurrentHashMap<Long, ActiveTracker>()
    private val segmentHandles = ConcurrentHashMap<Long, List<SegmentHandle>>()
    private val _liveSpeeds = MutableStateFlow(emptyMap<Long, Long>())
    val liveSpeeds = _liveSpeeds.asStateFlow()

    private val _liveBytes = MutableStateFlow(emptyMap<Long, Long>())
    val liveBytes = _liveBytes.asStateFlow()

    private val _publishingProgress = MutableStateFlow(emptyMap<Long, Float>())
    val publishingProgress = _publishingProgress.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val flushMutex = Mutex()
    private val pendingSamples = ArrayList<SpeedSampleEntity>(32)
    private val tickerLock = Any()
    private var tickerJob: Job? = null
    private var lastAnalyticsSampleElapsedMs: Long = 0L
    private var lastAnalyticsFlushElapsedMs: Long = 0L
    private var lastCheckpointFlushElapsedMs: Long = 0L
    fun register(downloadId: Long, token: String, initialBytes: Long, networkType: NetworkType) {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        trackers[downloadId] = ActiveTracker(
            token = token,
            bytes = AtomicLong(initialBytes),
            baseBytes = initialBytes,
            lastUiBytes = initialBytes,
            lastUiElapsedMs = nowElapsed,
            prevUiDelta = 0L,
            prevUiElapsedMs = 0L,
            lastAnalyticsBytes = initialBytes,
            lastAnalyticsTimeMs = nowWall,
            lastCheckpointedBytes = initialBytes,
            networkType = networkType
        )
        _liveBytes.update { it + (downloadId to initialBytes) }
        ensureTickerRunning()
    }

    fun registerSegments(downloadId: Long, handles: List<SegmentHandle>) {
        val activeHandlesProgress = handles.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
        trackers[downloadId]?.let { tracker ->
            tracker.baseBytes = (tracker.bytes.get() - activeHandlesProgress).coerceAtLeast(0L)
        }
        segmentHandles[downloadId] = handles
    }

    fun unregisterSegments(downloadId: Long) {
        segmentHandles.remove(downloadId)
    }

    fun reportAbsolute(downloadId: Long, totalDownloadedBytes: Long) {
        trackers[downloadId]?.bytes?.set(totalDownloadedBytes)
    }
    fun reportDelta(downloadId: Long, deltaBytes: Long) {
        if (deltaBytes <= 0L) return
        trackers[downloadId]?.bytes?.addAndGet(deltaBytes)
    }

    fun reportPublishProgress(downloadId: Long, fraction: Float) {
        _publishingProgress.update { it + (downloadId to fraction.coerceIn(0f, 1f)) }
    }

    fun clearPublishProgress(downloadId: Long) {
        _publishingProgress.update { if (downloadId in it) it - downloadId else it }
    }

    fun reportSegmentTick(downloadId: Long) {
        val handles = segmentHandles[downloadId] ?: return
        val tracker = trackers[downloadId] ?: return
        val doneInActive = handles.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
        tracker.bytes.set(tracker.baseBytes + doneInActive)
    }

    fun activeCount(): Int = trackers.size

    fun currentSpeed(downloadId: Long): Long = _liveSpeeds.value[downloadId] ?: 0L

    fun totalSpeed(): Long = _liveSpeeds.value.values.sum()

    suspend fun flushOnce() = tick(forceCheckpoint = true, forceAnalytics = true)
    private suspend fun tick(
        forceCheckpoint: Boolean,
        forceAnalytics: Boolean
    ) = flushMutex.withLock {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val takeSample = forceAnalytics || (nowElapsed - lastAnalyticsSampleElapsedMs) >= ANALYTICS_SAMPLE_INTERVAL_MS
        val flushAnalytics = forceAnalytics || (nowElapsed - lastAnalyticsFlushElapsedMs) >= ANALYTICS_FLUSH_INTERVAL_MS
        val doCheckpoint = forceCheckpoint || (nowElapsed - lastCheckpointFlushElapsedMs) >= CHECKPOINT_INTERVAL_MS

        val speeds = HashMap<Long, Long>(trackers.size)
        val bytesMap = HashMap<Long, Long>(trackers.size)
        val downloadUpdates = if (doCheckpoint) ArrayList<CheckpointDao.DownloadProgress>(trackers.size) else null

        for ((id, tracker) in trackers) {
            val current = tracker.bytes.get()
            val uiElapsed = (nowElapsed - tracker.lastUiElapsedMs).coerceAtLeast(1L)
            val uiDelta = (current - tracker.lastUiBytes).coerceAtLeast(0L)
            val windowBytes = tracker.prevUiDelta + uiDelta
            val windowMs = (tracker.prevUiElapsedMs + uiElapsed).coerceAtLeast(1L)
            val uiBps = (windowBytes * 1_000L) / windowMs

            tracker.prevUiDelta = uiDelta
            tracker.prevUiElapsedMs = uiElapsed
            tracker.lastUiBytes = current
            tracker.lastUiElapsedMs = nowElapsed

            speeds[id] = uiBps
            bytesMap[id] = current

            if (downloadUpdates != null && (forceCheckpoint || current != tracker.lastCheckpointedBytes)) {
                tracker.lastCheckpointedBytes = current
                downloadUpdates.add(
                    CheckpointDao.DownloadProgress(
                        downloadId = id,
                        downloadedBytes = current,
                        ownerToken = tracker.token
                    )
                )
            }

            if (takeSample) {
                val sampleElapsedMs = (nowWall - tracker.lastAnalyticsTimeMs).coerceAtLeast(1L)
                val sampleDelta = (current - tracker.lastAnalyticsBytes).coerceAtLeast(0L)
                val sampleBps = (sampleDelta * 1_000L) / sampleElapsedMs
                tracker.lastAnalyticsBytes = current
                tracker.lastAnalyticsTimeMs = nowWall
                pendingSamples.add(
                    SpeedSampleEntity(
                        downloadId = id,
                        timestamp = nowWall,
                        bytesPerSecond = sampleBps,
                        bytesDelta = sampleDelta,
                        networkType = tracker.networkType,
                        granularity = SampleGranularity.SECOND
                    )
                )
            }
        }
        if (takeSample) {
            lastAnalyticsSampleElapsedMs = nowElapsed
        }

        _liveSpeeds.update {
            speeds.filterKeys { id -> trackers.containsKey(id) }
        }
        _liveBytes.update {
            val next = HashMap<Long, Long>(trackers.size)
            for ((id, value) in bytesMap) {
                if (trackers.containsKey(id)) next[id] = value
            }
            for ((id, tracker) in trackers) {
                if (!next.containsKey(id)) next[id] = tracker.bytes.get()
            }
            next
        }

        if (downloadUpdates != null) {
            lastCheckpointFlushElapsedMs = nowElapsed
            val segUpdates = ArrayList<CheckpointDao.SegmentProgress>()
            for (handles in segmentHandles.values) {
                for (handle in handles) {
                    val dirtyByte = if (forceCheckpoint) handle.currentByte else handle.consumeDirtyCheckpoint()
                    if (dirtyByte != null) {
                        segUpdates.add(CheckpointDao.SegmentProgress(handle.rowId, dirtyByte))
                    }
                }
            }
            if (downloadUpdates.isNotEmpty() || segUpdates.isNotEmpty()) {
                runCatching { checkpointDao.checkpoint(downloadUpdates, segUpdates) }
            }
        }
        if (flushAnalytics && pendingSamples.isNotEmpty()) {
            lastAnalyticsFlushElapsedMs = nowElapsed
            val batch = ArrayList(pendingSamples)
            pendingSamples.clear()
            runCatching { analyticsDao.insertSamples(batch) }
        }
    }

    suspend fun finalizeAndRemove(downloadId: Long) = flushMutex.withLock {
        val handles = segmentHandles.remove(downloadId).orEmpty()
        val removed = trackers.remove(downloadId)
        if (removed != null) {
            val segUpdates = handles.map {
                CheckpointDao.SegmentProgress(it.rowId, it.currentByte)
            }
            runCatching {
                checkpointDao.checkpoint(
                    listOf(
                        CheckpointDao.DownloadProgress(
                            downloadId = downloadId,
                            downloadedBytes = removed.bytes.get(),
                            ownerToken = removed.token
                        )
                    ),
                    segUpdates
                )
            }
        }
        if (pendingSamples.isNotEmpty()) {
            val batch = ArrayList(pendingSamples)
            pendingSamples.clear()
            lastAnalyticsFlushElapsedMs = SystemClock.elapsedRealtime()
            runCatching { analyticsDao.insertSamples(batch) }
        }
        _liveSpeeds.update { it - downloadId }
        _liveBytes.update { it - downloadId }
        _publishingProgress.update { if (downloadId in it) it - downloadId else it }
    }

    private fun ensureTickerRunning() {
        synchronized(tickerLock) {
            if (tickerJob?.isActive == true) return
            val now = SystemClock.elapsedRealtime()
            lastAnalyticsSampleElapsedMs = now
            lastAnalyticsFlushElapsedMs = now
            lastCheckpointFlushElapsedMs = now
            tickerJob = scope.launch {
                try {
                    while (isActive && trackers.isNotEmpty()) {
                        delay(UI_TICK_MS)
                        tick(forceCheckpoint = false, forceAnalytics = false)
                    }
                } finally {
                    synchronized(tickerLock) {
                        tickerJob = null
                        if (trackers.isNotEmpty()) {
                            ensureTickerRunning()
                        }
                    }
                }
            }
        }
    }
    private companion object {
        const val UI_TICK_MS = 500L
        const val ANALYTICS_SAMPLE_INTERVAL_MS = 1_000L
        const val ANALYTICS_FLUSH_INTERVAL_MS = 5_000L
        const val CHECKPOINT_INTERVAL_MS = 5_000L
    }
}

/** One process-wide battery snapshot and cached threshold; no per-download polling. */
@Singleton
class BatteryGuard @Inject constructor(
    @ApplicationContext context: Context,
    settings: SettingsDataStore,
    dispatchers: AppDispatchers
) {
    private data class Battery(val percent: Int, val plugged: Boolean)

    private val battery = MutableStateFlow(Battery(100, true))
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)

    init {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent != null) update(intent)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        runCatching { context.registerReceiver(null, filter) }.getOrNull()?.let(::update)
    }

    val belowThreshold: StateFlow<Boolean> = combine(settings.settings, battery) { stored, state ->
        stored.pauseBelowBatteryPercent > 0 && !state.plugged && state.percent < stored.pauseBelowBatteryPercent
    }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, false)

    private fun update(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) {
            battery.value = Battery(
                percent = (level * 100f / scale).toInt(),
                plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            )
        }
    }
}

