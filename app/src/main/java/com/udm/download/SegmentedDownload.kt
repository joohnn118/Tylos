package com.udm.download

import android.os.SystemClock
import android.system.Os
import com.udm.common.*
import com.udm.data.*
import com.udm.network.AllowHttpTag
import com.udm.network.CachingDns
import com.udm.network.CapabilityProber
import com.udm.network.CleartextPolicyException
import com.udm.network.HostProfileCache
import com.udm.network.NetworkModule
import com.udm.network.SegmentedHttpClient
import com.udm.storage.StagingManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

@Singleton
class ActiveTransferRegistry @Inject constructor() {
    private val callsByDownload = ConcurrentHashMap<Long, CopyOnWriteArrayList<Call>>()

    fun register(downloadId: Long, call: Call) {
        callsByDownload.compute(downloadId) { _, existing ->
            (existing ?: CopyOnWriteArrayList()).apply { add(call) }
        }
    }

    fun unregister(downloadId: Long, call: Call) {
        callsByDownload.computeIfPresent(downloadId) { _, list ->
            list.remove(call)
            if (list.isEmpty()) null else list
        }
    }

    fun cancelAll(downloadId: Long) {
        val list = callsByDownload.remove(downloadId) ?: return
        list.forEach { call -> runCatching { call.cancel() } }
    }
}
/**
 * Unified 48-connection budget shared across Segmented, Single-connection, and HLS transfers.
 *
 * Anti-deadlock reservation: up to [reservedBaseSlots] (default 8, matching max concurrent downloads)
 * are protected as 1-per-transfer base slots. Any transfer's first connection may draw from the full
 * [totalConnections] pool, while extra connections (initial multi-segment slots or auto-ramp/HLS
 * parallel workers) may only draw from slots above the unallocated reservation floor.
 */
@Singleton
class ConnectionBudget internal constructor(
    val totalConnections: Int,
    val reservedBaseSlots: Int,
    val maxPerDownload: Int
) {
    @Inject
    constructor() : this(
        totalConnections = TOTAL,
        reservedBaseSlots = DEFAULT_RESERVED_BASE_SLOTS,
        maxPerDownload = MAX_PER_DOWNLOAD
    )

    companion object {
        const val TOTAL = NetworkModule.MAX_TOTAL_CONNECTIONS
        const val MAX_PER_DOWNLOAD = NetworkModule.MAX_CONNECTIONS_PER_HOST
        const val DEFAULT_RESERVED_BASE_SLOTS = 8
    }

    private val mutex = Mutex()
    private val heldByTransfer = HashMap<Long, Int>()
    private val inUseState = MutableStateFlow(0)
    private val stateVersion = MutableStateFlow(0L)

    private val _released = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val released: SharedFlow<Unit> = _released.asSharedFlow()

    val inUse: Int get() = inUseState.value
    val snapshot: Int get() = (totalConnections - inUseState.value).coerceAtLeast(0)

    suspend fun heldFor(transferId: Long): Int = mutex.withLock {
        heldByTransfer[transferId] ?: 0
    }

    /** Guarantees 1 base slot for [transferId], drawing from the full [totalConnections] pool. */
    suspend fun acquireBase(transferId: Long): Int =
        acquireInitial(transferId = transferId, desired = 1, maxForTransfer = 1)

    /**
     * Acquires 1 guaranteed base slot plus up to `desired - 1` extra slots (bounded by
     * [maxForTransfer] and the anti-deadlock reservation floor for other concurrent transfers).
     */
    suspend fun acquireInitial(
        transferId: Long,
        desired: Int,
        maxForTransfer: Int = maxPerDownload
    ): Int {
        val cap = maxForTransfer.coerceIn(1, maxPerDownload)
        val want = desired.coerceIn(1, cap)
        while (true) {
            val observedVersion = stateVersion.value
            val granted = mutex.withLock {
                val alreadyHeld = heldByTransfer[transferId] ?: 0
                val currentTotal = inUseState.value
                val headroomForTransfer = (cap - alreadyHeld).coerceAtLeast(0)
                if (headroomForTransfer == 0) return@withLock 0

                val needsBase = alreadyHeld == 0
                val grant = if (needsBase) {
                    if (currentTotal >= totalConnections) {
                        0
                    } else {
                        val activeAfterBase = heldByTransfer.size + 1
                        val reservedForOthers = (reservedBaseSlots - activeAfterBase).coerceAtLeast(0)
                        val sharedFreeAfterBase = (totalConnections - (currentTotal + 1) - reservedForOthers).coerceAtLeast(0)
                        val extraWanted = (minOf(want, headroomForTransfer) - 1).coerceAtLeast(0)
                        1 + minOf(extraWanted, sharedFreeAfterBase)
                    }
                } else {
                    val reservedForOthers = (reservedBaseSlots - heldByTransfer.size).coerceAtLeast(0)
                    val sharedFree = (totalConnections - currentTotal - reservedForOthers).coerceAtLeast(0)
                    minOf(want, headroomForTransfer, sharedFree)
                }

                if (grant > 0) {
                    heldByTransfer[transferId] = alreadyHeld + grant
                    inUseState.value = currentTotal + grant
                    stateVersion.value = stateVersion.value + 1L
                }
                grant
            }
            if (granted > 0) return granted
            stateVersion.first { it != observedVersion }
        }
    }

    /** Non-blocking acquire of 1 extra slot above the anti-deadlock reservation floor. */
    suspend fun tryAcquireExtra(
        transferId: Long,
        maxForTransfer: Int = maxPerDownload
    ): Boolean = mutex.withLock {
        val cap = maxForTransfer.coerceIn(1, maxPerDownload)
        val alreadyHeld = heldByTransfer[transferId] ?: 0
        if (alreadyHeld >= cap) return@withLock false

        val currentTotal = inUseState.value
        val activeAfter = if (alreadyHeld == 0) heldByTransfer.size + 1 else heldByTransfer.size
        val reservedForOthers = (reservedBaseSlots - activeAfter).coerceAtLeast(0)
        val limit = if (alreadyHeld == 0) totalConnections else (totalConnections - reservedForOthers)
        if (currentTotal < limit) {
            heldByTransfer[transferId] = alreadyHeld + 1
            inUseState.value = currentTotal + 1
            stateVersion.value = stateVersion.value + 1L
            true
        } else {
            false
        }
    }

    /** Releases up to [count] slots currently held by [transferId]. Safe against over-release. */
    suspend fun release(transferId: Long, count: Int) {
        if (count <= 0) return
        val releasedAny = mutex.withLock {
            val currentHeld = heldByTransfer[transferId] ?: return@withLock false
            val toRelease = minOf(count, currentHeld)
            val remaining = currentHeld - toRelease
            if (remaining <= 0) {
                heldByTransfer.remove(transferId)
            } else {
                heldByTransfer[transferId] = remaining
            }
            inUseState.value = (inUseState.value - toRelease).coerceAtLeast(0)
            stateVersion.value = stateVersion.value + 1L
            toRelease > 0
        }
        if (releasedAny) {
            _released.tryEmit(Unit)
        }
    }

    /** Releases every slot held by [transferId] (idempotent leak guard for finally blocks). */
    suspend fun releaseAll(transferId: Long) {
        val releasedAny = mutex.withLock {
            val currentHeld = heldByTransfer.remove(transferId) ?: return@withLock false
            if (currentHeld <= 0) return@withLock false
            inUseState.value = (inUseState.value - currentHeld).coerceAtLeast(0)
            stateVersion.value = stateVersion.value + 1L
            true
        }
        if (releasedAny) {
            _released.tryEmit(Unit)
        }
    }
}
object SegmentPlanner {

    const val MIN_SEGMENT_BYTES = 512L * 1024
    const val MIN_SPLIT_CHUNK_BYTES = 256L * 1024
    const val MIN_SEGMENTABLE_TOTAL = 2L * 1024 * 1024
    const val ALIGNMENT = 64L * 1024
    fun autoInitialConnections(totalBytes: Long, hostCap: Int): Int {
        if (totalBytes < MIN_SEGMENTABLE_TOTAL) return 1
        val sizeBased = when {
            totalBytes < 32L * 1024L * 1024L -> 2
            totalBytes < 128L * 1024L * 1024L -> 4
            totalBytes < 512L * 1024L * 1024L -> 6
            else -> 8
        }
        val byCapacity = (totalBytes / MIN_SEGMENT_BYTES).toInt().coerceAtLeast(1)
        return minOf(sizeBased, hostCap.coerceIn(1, ConnectionBudget.MAX_PER_DOWNLOAD), byCapacity)
    }

    fun desiredConnections(totalBytes: Long, userPreference: Int): Int {
        if (totalBytes < MIN_SEGMENTABLE_TOTAL) return 1
        val byCapacity = (totalBytes / MIN_SEGMENT_BYTES).toInt()
        return userPreference.coerceIn(1, ConnectionBudget.MAX_PER_DOWNLOAD)
            .coerceAtMost(byCapacity)
            .coerceAtLeast(1)
    }

    data class Range(val index: Int, val startByte: Long, val endByte: Long) {
        val length: Long get() = endByte - startByte + 1
    }

    fun plan(totalBytes: Long, connections: Int): List<Range> {
        require(totalBytes > 0) { "total must be positive" }
        val count = connections.coerceAtLeast(1)
        if (count == 1) return listOf(Range(0, 0, totalBytes - 1))

        val nominal = totalBytes / count
        val ranges = ArrayList<Range>(count)
        var start = 0L
        for (i in 0 until count) {
            val isLast = i == count - 1
            val rawEnd = if (isLast) totalBytes - 1 else align(start + nominal) - 1
            val end = rawEnd.coerceAtMost(totalBytes - 1)
            if (start > end) break
            ranges += Range(ranges.size, start, end)
            start = end + 1
            if (start >= totalBytes) break
        }
        val last = ranges.last()
        if (last.endByte < totalBytes - 1) {
            ranges[ranges.lastIndex] = last.copy(endByte = totalBytes - 1)
        }
        return ranges
    }

    fun toEntities(downloadId: Long, ranges: List<Range>): List<DownloadSegmentEntity> =
        ranges.map {
            DownloadSegmentEntity(
                downloadId = downloadId,
                index = it.index,
                startByte = it.startByte,
                endByte = it.endByte,
                currentByte = it.startByte,
                status = SegmentStatus.PENDING
            )
        }

    fun splitPoint(currentByte: Long, endByte: Long): Long? {
        val remaining = endByte - currentByte + 1
        if (remaining < MIN_SPLIT_CHUNK_BYTES * 2) return null
        var candidate = align(currentByte + remaining / 2)
        if (candidate < currentByte + MIN_SPLIT_CHUNK_BYTES) {
            candidate += ALIGNMENT
        }
        if (candidate < currentByte + MIN_SPLIT_CHUNK_BYTES) return null
        if (candidate > endByte - MIN_SPLIT_CHUNK_BYTES + 1) return null
        return candidate
    }

    fun isContiguousCover(segments: List<DownloadSegmentEntity>, totalBytes: Long): Boolean {
        if (totalBytes <= 0L || segments.isEmpty()) return false
        val sorted = segments.sortedBy { it.startByte }
        if (sorted.first().startByte != 0L) return false
        if (sorted.last().endByte != totalBytes - 1) return false
        for (i in 1 until sorted.size) {
            if (sorted[i].startByte != sorted[i - 1].endByte + 1) return false
        }
        return true
    }

    private fun align(value: Long): Long = (value / ALIGNMENT) * ALIGNMENT
}

class PositionedStagingFile(file: File, preallocateTo: Long?) : Closeable {

    private val raf = RandomAccessFile(file, "rw")
    private val channel: FileChannel = raf.channel
    init {
        if (preallocateTo != null) {
            val currentLen = raf.length()
            if (currentLen > preallocateTo) {
                runCatching { raf.setLength(preallocateTo) }
            } else if (preallocateTo <= StagingManager.PREALLOCATE_LIMIT_BYTES && currentLen < preallocateTo) {
                val allocated = runCatching {
                    Os.posix_fallocate(raf.fd, 0L, preallocateTo)
                    true
                }.getOrDefault(false)
                if (!allocated) {
                    runCatching { raf.setLength(preallocateTo) }
                }
            }
        }
    }
    fun writeAt(position: Long, data: ByteArray, length: Int) {
        val buffer = ByteBuffer.wrap(data, 0, length)
        var pos = position
        while (buffer.hasRemaining()) {
            pos += channel.write(buffer, pos)
        }
    }

    fun sync() {
        runCatching { channel.force(true) }
    }

    override fun close() {
        sync()
        runCatching { channel.close() }
        runCatching { raf.close() }
    }
}
class SegmentHandle(
    val rowId: Long,
    val index: Int,
    val startByte: Long,
    initialEndByte: Long,
    initialCurrentByte: Long
) {
    private val _endByte = AtomicLong(initialEndByte)
    private val _currentByte = AtomicLong(initialCurrentByte)
    private val lastCheckpointedByte = AtomicLong(initialCurrentByte)
    private val claimed = AtomicBoolean(false)
    private val startedAtElapsedMs = AtomicLong(0L)
    private val lastProgressElapsedMs = AtomicLong(0L)
    private val speedBytesPerSec = AtomicLong(0L)

    val boundaryLock = Mutex()

    var endByte: Long
        get() = _endByte.get()
        set(value) { _endByte.set(value) }

    var currentByte: Long
        get() = _currentByte.get()
        set(value) { _currentByte.set(value) }

    val remaining: Long get() = endByte - currentByte + 1
    val isComplete: Boolean get() = currentByte > endByte
    fun tryClaim(): Boolean = !isComplete && claimed.compareAndSet(false, true)

    fun releaseClaim() {
        claimed.set(false)
    }

    fun advance(bytes: Int): Long = _currentByte.addAndGet(bytes.toLong())

    fun consumeDirtyCheckpoint(): Long? {
        val current = _currentByte.get()
        val prev = lastCheckpointedByte.get()
        if (current == prev) return null
        return if (lastCheckpointedByte.compareAndSet(prev, current)) current else current
    }

    fun markAttemptStarted(nowElapsedMs: Long) {
        startedAtElapsedMs.compareAndSet(0L, nowElapsedMs)
        lastProgressElapsedMs.set(nowElapsedMs)
        speedBytesPerSec.set(0L)
    }

    fun recordRateSample(nowElapsedMs: Long, bytesPerSec: Long) {
        lastProgressElapsedMs.set(nowElapsedMs)
        val prev = speedBytesPerSec.get()
        val smoothed = if (prev <= 0L) bytesPerSec else (prev * 3L + bytesPerSec * 7L) / 10L
        speedBytesPerSec.set(smoothed.coerceAtLeast(1L))
    }

    fun estimatedRemainingMs(nowElapsedMs: Long): Long {
        val rem = remaining
        if (rem <= 0L) return 0L
        val lastProg = lastProgressElapsedMs.get()
        val idleMs = if (lastProg > 0L) (nowElapsedMs - lastProg).coerceAtLeast(0L) else 0L
        if (idleMs >= 3_000L) {
            return (Long.MAX_VALUE / 4L) + rem
        }
        val speed = speedBytesPerSec.get()
        return if (speed > 0L) {
            (rem * 1_000L) / speed
        } else {
            rem
        }
    }
}
class ActiveCallWatch(
    val id: Long,
    val call: Call,
    val segmentIndex: Int
) {
    val stalled = AtomicBoolean(false)
    val waitingSinceElapsedMs = AtomicLong(0L)
    private val streamStartedAtMs = AtomicLong(0L)
    private val speedWindowStartMs = AtomicLong(0L)
    private val speedWindowBytes = AtomicLong(0L)
    private val lastMeasuredBps = AtomicLong(-1L)
    private val belowThresholdSinceMs = AtomicLong(0L)
    @Volatile
    var timeoutMs: Long = STALL_CONNECT_TIMEOUT_MS

    fun beginNetworkWait(timeoutMillis: Long) {
        timeoutMs = timeoutMillis
        waitingSinceElapsedMs.set(SystemClock.elapsedRealtime())
    }

    fun endNetworkWait() {
        waitingSinceElapsedMs.set(0L)
    }

    fun beginStreaming() {
        val now = SystemClock.elapsedRealtime()
        streamStartedAtMs.set(now)
        speedWindowStartMs.set(now)
        speedWindowBytes.set(0L)
        lastMeasuredBps.set(-1L)
        belowThresholdSinceMs.set(0L)
    }

    fun recordStreamBytes(count: Int) {
        if (count <= 0) return
        val accumulated = speedWindowBytes.addAndGet(count.toLong())
        val start = speedWindowStartMs.get()
        if (start <= 0L) {
            speedWindowStartMs.set(SystemClock.elapsedRealtime())
            return
        }
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - start
        if (elapsed >= SPEED_BUCKET_MS) {
            val bps = (accumulated * 1_000L) / elapsed.coerceAtLeast(1L)
            lastMeasuredBps.set(bps)
            speedWindowStartMs.set(now)
            speedWindowBytes.set(0L)
        }
    }

    fun currentSpeedBps(nowElapsedMs: Long): Long {
        val started = streamStartedAtMs.get()
        if (started <= 0L || (nowElapsedMs - started) < SPEED_WARMUP_MS) return -1L
        val winStart = speedWindowStartMs.get()
        val elapsed = (nowElapsedMs - winStart).coerceAtLeast(0L)
        return when {
            elapsed >= SPEED_WARMUP_MS -> (speedWindowBytes.get() * 1_000L) / elapsed.coerceAtLeast(1L)
            else -> lastMeasuredBps.get()
        }
    }

    fun checkLowSpeedStall(
        nowElapsedMs: Long,
        thresholdBps: Long,
        requiredDurationMs: Long
    ): Boolean {
        val bps = currentSpeedBps(nowElapsedMs)
        if (bps < 0L) return false
        if (bps >= thresholdBps) {
            belowThresholdSinceMs.set(0L)
            return false
        }
        belowThresholdSinceMs.compareAndSet(0L, nowElapsedMs)
        val since = belowThresholdSinceMs.get()
        return since > 0L && (nowElapsedMs - since) >= requiredDurationMs
    }

    companion object {
        const val STALL_CONNECT_TIMEOUT_MS = 8_000L
        const val STALL_READ_TIMEOUT_MS = 7_000L
        const val LOW_SPEED_WINDOW_MS = 7_000L

        const val VPN_CONNECT_TIMEOUT_MS = 12_000L
        const val VPN_READ_TIMEOUT_MS = 12_000L
        const val VPN_LOW_SPEED_WINDOW_MS = 10_000L

        const val HARD_FLOOR_LOW_SPEED_BPS = 2L * 1024L
        const val RELATIVE_MIN_PEER_AVG_BPS = 32L * 1024L
        const val RELATIVE_MAX_THRESHOLD_BPS = 16L * 1024L
        private const val SPEED_BUCKET_MS = 2_000L
        private const val SPEED_WARMUP_MS = 1_500L
    }
}

class SegmentWorker(
    private val client: OkHttpClient,
    private val activeCalls: ActiveTransferRegistry,
    private val config: Config
) {
    data class Config(
        val downloadId: Long,
        val url: String,
        val allowInsecureHttp: Boolean,
        val ifRangeValidator: String?,
        val expectedETag: String?,
        val expectedLastModified: String?,
        val totalBytes: Long,
        val extraHeaders: Map<String, String>,
        val isVpnActive: Boolean = false
    )

    sealed interface Outcome {
        data object Completed : Outcome
        data object Stopped : Outcome
        data class Stalled(val madeProgress: Boolean) : Outcome
        data class Incompatible(val reason: String) : Outcome
        data class Failed(val error: AppError, val madeProgress: Boolean = false) : Outcome
    }
    suspend fun run(
        handle: SegmentHandle,
        file: PositionedStagingFile,
        rate: suspend (Int) -> Unit,
        shouldContinue: () -> Boolean,
        onProgress: (Int) -> Unit,
        onWatchStart: (ActiveCallWatch) -> Unit,
        onWatchEnd: (ActiveCallWatch) -> Unit,
        reusableBuffer: ByteArray = ByteArray(WRITE_BUFFER_BYTES),
        forceFreshConnection: Boolean = false
    ): Outcome {
        val (rangeStart, rangeEnd) = handle.boundaryLock.withLock {
            handle.currentByte to handle.endByte
        }
        if (rangeStart > rangeEnd) return Outcome.Completed
        if (!shouldContinue()) return Outcome.Stopped

        val request = Request.Builder()
            .url(config.url)
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=$rangeStart-$rangeEnd")
            .apply {
                if (forceFreshConnection) header("Connection", "close")
                config.ifRangeValidator?.let { header("If-Range", it) }
                config.extraHeaders.forEach { (k, v) -> header(k, v) }
            }
            .tag(AllowHttpTag::class.java, AllowHttpTag(config.allowInsecureHttp))
            .build()

        val call = client.newCall(request)
        val watch = ActiveCallWatch(watchIdSeq.incrementAndGet(), call, handle.index)
        activeCalls.register(config.downloadId, call)
        onWatchStart(watch)
        handle.markAttemptStarted(SystemClock.elapsedRealtime())

        if (!shouldContinue()) {
            call.cancel()
            onWatchEnd(watch)
            activeCalls.unregister(config.downloadId, call)
            return Outcome.Stopped
        }

        val madeProgressFlag = AtomicBoolean(false)
        val connectTimeoutMs = if (config.isVpnActive) {
            ActiveCallWatch.VPN_CONNECT_TIMEOUT_MS
        } else {
            ActiveCallWatch.STALL_CONNECT_TIMEOUT_MS
        }

        return try {
            watch.beginNetworkWait(connectTimeoutMs)
            val response = try {
                call.execute()
            } finally {
                watch.endNetworkWait()
            }

            response.use { resp ->
                when {
                    !shouldContinue() -> Outcome.Stopped

                    resp.code == 200 ->
                        Outcome.Incompatible("server ignored Range and returned 200")

                    resp.code == 416 -> {
                        val alreadyDone = handle.boundaryLock.withLock { handle.isComplete }
                        when {
                            alreadyDone -> Outcome.Completed
                            rangeStart < config.totalBytes ->
                                Outcome.Incompatible("server returned 416 on valid range")
                            else -> Outcome.Failed(httpError(resp.code))
                        }
                    }

                    resp.code != 206 ->
                        Outcome.Failed(httpError(resp.code))

                    else -> {
                        val echo = resp.header("Content-Range")
                            ?: return Outcome.Incompatible("206 without Content-Range")
                        validateEcho(echo, rangeStart)?.let { return Outcome.Incompatible(it) }
                        validateHeaders(resp)?.let { return Outcome.Incompatible(it) }
                        stream(
                            call = call,
                            response = resp,
                            handle = handle,
                            file = file,
                            watch = watch,
                            madeProgressFlag = madeProgressFlag,
                            rate = rate,
                            shouldContinue = shouldContinue,
                            onProgress = onProgress,
                            buffer = reusableBuffer
                        )
                    }
                }
            }
        } catch (e: CleartextPolicyException) {
            Outcome.Failed(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
        } catch (e: IOException) {
            val completedNow = handle.boundaryLock.withLock { handle.isComplete }
            when {
                !shouldContinue() -> Outcome.Stopped
                completedNow -> Outcome.Completed
                watch.stalled.get() -> Outcome.Stalled(madeProgressFlag.get())
                call.isCanceled() -> Outcome.Stopped
                else -> {
                    RedactingLogger.e(TAG, "Segment ${handle.index} IO: ${e.javaClass.simpleName}")
                    Outcome.Failed(
                        AppError(ErrorClass.TRANSIENT, "segment_io", "A connection was interrupted."),
                        madeProgress = madeProgressFlag.get()
                    )
                }
            }
        } finally {
            watch.endNetworkWait()
            onWatchEnd(watch)
            activeCalls.unregister(config.downloadId, call)
        }
    }

    private fun validateEcho(header: String, expectedStart: Long): String? {
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes", ignoreCase = true)) {
            return "unsupported Content-Range unit"
        }
        val spec = trimmed.substring(5).trim()
        val rangePart = spec.substringBefore('/')
        val totalPart = spec.substringAfter('/', "")
        val echoStart = rangePart.substringBefore('-').trim().toLongOrNull()
            ?: return "unparseable Content-Range"
        if (echoStart != expectedStart) return "Content-Range start $echoStart != requested $expectedStart"
        val echoTotal = totalPart.trim().takeIf { it.isNotEmpty() && it != "*" }?.toLongOrNull()
        if (echoTotal != null && echoTotal != config.totalBytes) {
            return "resource size changed: $echoTotal != ${config.totalBytes}"
        }
        return null
    }
    private fun validateHeaders(response: Response): String? {
        val expectedETag = config.expectedETag?.trim()?.takeIf { it.isNotEmpty() }
        val respETag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
        val bothStrongETags = expectedETag != null && respETag != null &&
                !expectedETag.startsWith("W/", ignoreCase = true) &&
                !respETag.startsWith("W/", ignoreCase = true)
        if (bothStrongETags && respETag != expectedETag) {
            return "Strong ETag changed mid-transfer"
        }
        return null
    }
    private suspend fun stream(
        call: Call,
        response: Response,
        handle: SegmentHandle,
        file: PositionedStagingFile,
        watch: ActiveCallWatch,
        madeProgressFlag: AtomicBoolean,
        rate: suspend (Int) -> Unit,
        shouldContinue: () -> Boolean,
        onProgress: (Int) -> Unit,
        buffer: ByteArray
    ): Outcome {
        val body = response.body ?: return Outcome.Failed(
            AppError(ErrorClass.TRANSIENT, "empty_body", "The server sent no data.")
        )
        val baseReadTimeoutMs = if (config.isVpnActive) {
            ActiveCallWatch.VPN_READ_TIMEOUT_MS
        } else {
            ActiveCallWatch.STALL_READ_TIMEOUT_MS
        }
        val stallReadTimeoutMs = baseReadTimeoutMs + (handle.index % 3) * 500L
        watch.beginStreaming()
        var pendingWriteStart = handle.currentByte
        var buffered = 0
        var windowStartMs = SystemClock.elapsedRealtime()
        var lastFlushMs = windowStartMs
        var windowBytes = 0L

        fun flushPending(now: Long): Boolean {
            if (buffered <= 0) return false
            val maxAllowed = (handle.endByte - pendingWriteStart + 1).coerceAtLeast(0L)
            val toWrite = minOf(buffered.toLong(), maxAllowed).toInt()
            val clipped = toWrite < buffered
            if (toWrite > 0) {
                file.writeAt(pendingWriteStart, buffer, toWrite)
                handle.advance(toWrite)
                pendingWriteStart += toWrite
                madeProgressFlag.set(true)
                windowBytes += toWrite
                val elapsed = now - windowStartMs
                if (elapsed >= 500L) {
                    val bps = (windowBytes * 1_000L) / elapsed.coerceAtLeast(1L)
                    handle.recordRateSample(now, bps)
                    windowStartMs = now
                    windowBytes = 0L
                }
                onProgress(toWrite)
            }
            buffered = 0
            lastFlushMs = now
            return clipped
        }

        body.byteStream().use { input ->
            while (true) {
                coroutineContext.ensureActive()
                if (!shouldContinue()) {
                    if (buffered > 0) flushPending(SystemClock.elapsedRealtime())
                    return Outcome.Stopped
                }

                val roomAfterBuffered = handle.endByte - (pendingWriteStart + buffered) + 1
                if (roomAfterBuffered <= 0L) {
                    flushPending(SystemClock.elapsedRealtime())
                    runCatching { call.cancel() }
                    break
                }

                val freeInBuffer = buffer.size - buffered
                val allowed = minOf(roomAfterBuffered, freeInBuffer.toLong()).toInt()
                if (allowed <= 0) {
                    val clipped = flushPending(SystemClock.elapsedRealtime())
                    if (clipped) {
                        runCatching { call.cancel() }
                        break
                    }
                    continue
                }

                watch.beginNetworkWait(stallReadTimeoutMs)
                val read = try {
                    input.read(buffer, buffered, allowed)
                } catch (io: IOException) {
                    if (buffered > 0) {
                        runCatching { flushPending(SystemClock.elapsedRealtime()) }
                    }
                    throw io
                } finally {
                    watch.endNetworkWait()
                }

                if (read == -1) {
                    if (buffered > 0) flushPending(SystemClock.elapsedRealtime())
                    break
                }
                if (!shouldContinue()) {
                    if (buffered > 0) flushPending(SystemClock.elapsedRealtime())
                    return Outcome.Stopped
                }
                if (watch.stalled.get()) {
                    if (buffered > 0) flushPending(SystemClock.elapsedRealtime())
                    return Outcome.Stalled(madeProgressFlag.get())
                }
                watch.recordStreamBytes(read)
                rate(read)
                if (!shouldContinue()) {
                    if (buffered > 0) flushPending(SystemClock.elapsedRealtime())
                    return Outcome.Stopped
                }

                buffered += read
                val now = SystemClock.elapsedRealtime()
                val reachedEnd = (pendingWriteStart + buffered) > handle.endByte
                if (buffered >= buffer.size || reachedEnd || (now - lastFlushMs) >= FLUSH_INTERVAL_MS) {
                    val clipped = flushPending(now)
                    if (clipped || reachedEnd) {
                        runCatching { call.cancel() }
                        break
                    }
                }
            }
        }

        val completed = handle.isComplete
        return when {
            !shouldContinue() -> Outcome.Stopped
            completed -> Outcome.Completed
            watch.stalled.get() -> Outcome.Stalled(madeProgressFlag.get())
            else -> Outcome.Failed(
                AppError(
                    ErrorClass.TRANSIENT,
                    "segment_short",
                    "The server closed the connection before the range finished."
                ),
                madeProgress = madeProgressFlag.get()
            )
        }
    }

    private fun httpError(code: Int): AppError = CapabilityProber.mapHttpFailure(code)
    companion object {
        const val WRITE_BUFFER_BYTES = 512 * 1024
        private const val FLUSH_INTERVAL_MS = 1_000L
        private const val TAG = "SegmentWorker"
        private val watchIdSeq = AtomicLong(0L)
    }
}
class SegmentedTransfer @Inject constructor(
    @SegmentedHttpClient private val client: OkHttpClient,
    private val activeCalls: ActiveTransferRegistry,
    private val segmentDao: SegmentDao,
    private val budget: ConnectionBudget,
    private val aggregator: ProgressAggregator,
    private val hostProfiles: HostProfileCache,
    private val dispatchers: AppDispatchers
) {
    data class Config(
        val downloadId: Long,
        val url: String,
        val host: String = "",
        val allowInsecureHttp: Boolean,
        val ifRangeValidator: String?,
        val expectedETag: String?,
        val expectedLastModified: String?,
        val totalBytes: Long,
        val extraHeaders: Map<String, String>,
        val desiredConnections: Int,
        val maxConnections: Int = desiredConnections,
        val isVpnActive: Boolean = false
    )
    sealed interface Outcome {
        data object Completed : Outcome
        data object Stopped : Outcome
        data class Incompatible(val reason: String) : Outcome
        data class Failed(val error: AppError) : Outcome
    }
    suspend fun run(
        config: Config,
        stagingFile: File,
        segments: List<DownloadSegmentEntity>,
        rate: suspend (Int) -> Unit,
        shouldContinue: () -> Boolean,
        clientOverride: OkHttpClient? = null,
        isRateLimited: () -> Boolean = { false }
    ): Outcome = coroutineScope {
        val effectiveClient = clientOverride ?: client
        val handles = CopyOnWriteArrayList(
            segments.filter { it.status != SegmentStatus.DONE }.map {
                SegmentHandle(it.id, it.index, it.startByte, it.endByte, it.currentByte)
            }
        )
        if (handles.isEmpty()) return@coroutineScope Outcome.Completed

        aggregator.registerSegments(config.downloadId, handles)
        val granted = budget.acquireInitial(
            transferId = config.downloadId,
            desired = config.desiredConnections.coerceAtMost(handles.size),
            maxForTransfer = config.maxConnections
        )
        val held = AtomicInteger(granted)
        val peakConnections = AtomicInteger(granted)
        var file: PositionedStagingFile? = null
        val workerConfig = SegmentWorker.Config(
            downloadId = config.downloadId,
            url = config.url,
            allowInsecureHttp = config.allowInsecureHttp,
            ifRangeValidator = config.ifRangeValidator,
            expectedETag = config.expectedETag,
            expectedLastModified = config.expectedLastModified,
            totalBytes = config.totalBytes,
            extraHeaders = config.extraHeaders,
            isVpnActive = config.isVpnActive
        )
        val terminalRef = AtomicReference<Outcome?>(null)
        fun recordTerminal(value: Outcome) {
            if (terminalRef.compareAndSet(null, value)) {
                activeCalls.cancelAll(config.downloadId)
            }
        }

        val workerIdSeq = AtomicLong(0L)
        val activeJobs = ConcurrentHashMap<Long, Job>()
        val activeWatches = ConcurrentHashMap<Long, ActiveCallWatch>()
        val splitMutex = Mutex()
        val dynamicMaxConnections = AtomicInteger(config.desiredConnections)
        val maxSegments = (config.maxConnections * 8).coerceIn(16, MAX_TOTAL_SEGMENTS)
        val bytesReported = AtomicLong(0L)
        val hostThrottled = AtomicBoolean(false)
        val supervisor = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + supervisor + dispatchers.transfer)

        fun claimNextPending(): SegmentHandle? =
            handles.firstOrNull { !it.isComplete && it.tryClaim() }

        suspend fun stealOrClaimWork(): SegmentHandle? = splitMutex.withLock {
            claimNextPending()?.let { return@withLock it }
            if (handles.size >= maxSegments) return@withLock null
            val now = SystemClock.elapsedRealtime()
            val candidates = handles
                .filter { !it.isComplete && it.remaining >= SegmentPlanner.MIN_SPLIT_CHUNK_BYTES * 2 }
                .sortedByDescending { it.estimatedRemainingMs(now) }
            for (donor in candidates) {
                val stolen = trySplit(config.downloadId, donor)
                if (stolen != null && stolen.tryClaim()) {
                    handles += stolen
                    return@withLock stolen
                }
            }
            null
        }

        fun launchWorker(initialHandle: SegmentHandle, stagingHandle: PositionedStagingFile) {
            val workerId = workerIdSeq.incrementAndGet()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val workerBuffer = ByteArray(SegmentWorker.WRITE_BUFFER_BYTES)
                try {
                    var currentHandle: SegmentHandle? = initialHandle
                    while (isActive && currentHandle != null && terminalRef.get() == null) {
                        val handle = currentHandle
                        var attempt = 0
                        var consecutiveStalls = 0
                        var completedSegment = false

                        while (isActive && !handle.isComplete && terminalRef.get() == null) {
                            if (!shouldContinue()) {
                                recordTerminal(Outcome.Stopped)
                                return@launch
                            }
                            val outcome = SegmentWorker(effectiveClient, activeCalls, workerConfig).run(
                                handle = handle,
                                file = stagingHandle,
                                rate = rate,
                                shouldContinue = { shouldContinue() && terminalRef.get() == null },
                                onProgress = { delta ->
                                    bytesReported.addAndGet(delta.toLong())
                                    aggregator.reportDelta(config.downloadId, delta.toLong())
                                },
                                onWatchStart = { watch -> activeWatches[watch.id] = watch },
                                onWatchEnd = { watch -> activeWatches.remove(watch.id) },
                                reusableBuffer = workerBuffer,
                                forceFreshConnection = attempt > 0 || consecutiveStalls > 0
                            )
                            when (outcome) {
                                SegmentWorker.Outcome.Completed -> {
                                    withContext(NonCancellable) {
                                        segmentDao.updateProgress(handle.rowId, handle.currentByte)
                                        segmentDao.updateStatus(handle.rowId, SegmentStatus.DONE)
                                    }
                                    completedSegment = true
                                    break
                                }
                                SegmentWorker.Outcome.Stopped -> {
                                    withContext(NonCancellable) {
                                        segmentDao.updateProgress(handle.rowId, handle.currentByte)
                                    }
                                    recordTerminal(Outcome.Stopped)
                                    return@launch
                                }
                                is SegmentWorker.Outcome.Stalled -> {
                                    withContext(NonCancellable) {
                                        segmentDao.updateProgress(handle.rowId, handle.currentByte)
                                    }
                                    if (!shouldContinue()) {
                                        recordTerminal(Outcome.Stopped)
                                        return@launch
                                    }
                                    if (outcome.madeProgress) {
                                        consecutiveStalls = 0
                                        attempt = 0
                                    } else {
                                        consecutiveStalls++
                                    }
                                    if (consecutiveStalls >= MAX_CONSECUTIVE_STALLS) {
                                        recordTerminal(
                                            Outcome.Failed(
                                                AppError(
                                                    ErrorClass.TRANSIENT,
                                                    "segment_stalled",
                                                    "Connection stalled repeatedly."
                                                )
                                            )
                                        )
                                        return@launch
                                    }
                                    if (config.host.isNotBlank()) CachingDns.evict(config.host)
                                    RedactingLogger.w(
                                        TAG,
                                        "Replacing stalled socket for segment ${handle.index} (stall #$consecutiveStalls)"
                                    )
                                    delay(300L * consecutiveStalls.coerceAtLeast(1) + (0..200).random())
                                }
                                is SegmentWorker.Outcome.Incompatible -> {
                                    RedactingLogger.w(TAG, "Segmentation abandoned: ${outcome.reason}")
                                    recordTerminal(Outcome.Incompatible(outcome.reason))
                                    return@launch
                                }
                                is SegmentWorker.Outcome.Failed -> {
                                    withContext(NonCancellable) {
                                        segmentDao.updateProgress(handle.rowId, handle.currentByte)
                                    }
                                    if (!shouldContinue()) {
                                        recordTerminal(Outcome.Stopped)
                                        return@launch
                                    }
                                    if (outcome.error.httpStatus == 429 || outcome.error.httpStatus == 503) {
                                        hostThrottled.set(true)
                                        val reducedCap = hostProfiles.recordThrottle(config.host, held.get())
                                        dynamicMaxConnections.updateAndGet { cur -> minOf(cur, reducedCap) }
                                        if (held.get() > reducedCap && held.get() > 1) {
                                            handle.releaseClaim()
                                            return@launch
                                        }
                                    }
                                    if (outcome.madeProgress) {
                                        attempt = 0
                                        consecutiveStalls = 0
                                    } else {
                                        attempt++
                                    }
                                    if (outcome.error.errorClass != ErrorClass.TRANSIENT || attempt >= MAX_SEGMENT_ATTEMPTS) {
                                        recordTerminal(Outcome.Failed(outcome.error))
                                        return@launch
                                    }
                                    if (config.host.isNotBlank()) CachingDns.evict(config.host)
                                    val backoffMs = (750L * attempt * attempt).coerceAtMost(8_000L) + (0..400).random()
                                    delay(backoffMs)
                                }
                            }
                        }

                        if (!completedSegment && handle.isComplete) {
                            withContext(NonCancellable) {
                                segmentDao.updateProgress(handle.rowId, handle.currentByte)
                                segmentDao.updateStatus(handle.rowId, SegmentStatus.DONE)
                            }
                        }

                        if (terminalRef.get() != null || !shouldContinue()) break
                        if (held.get() > dynamicMaxConnections.get()) break
                        currentHandle = stealOrClaimWork()
                    }
                } finally {
                    activeJobs.remove(workerId)
                    withContext(NonCancellable) {
                        if (held.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                            budget.release(config.downloadId, 1)
                        }
                    }
                }
            }
            activeJobs[workerId] = job
            job.invokeOnCompletion { activeJobs.remove(workerId, job) }
            job.start()
        }

        try {
            val openedFile = PositionedStagingFile(stagingFile, preallocateTo = config.totalBytes)
            file = openedFile

            val stopWatcher = scope.launch {
                while (isActive) {
                    if (!shouldContinue()) {
                        activeCalls.cancelAll(config.downloadId)
                        supervisor.cancelChildren()
                        break
                    }
                    if (terminalRef.get() != null) {
                        activeCalls.cancelAll(config.downloadId)
                        break
                    }
                    delay(100L)
                }
            }
            val stallWatchdog = scope.launch {
                val lowSpeedWindowMs = if (config.isVpnActive) {
                    ActiveCallWatch.VPN_LOW_SPEED_WINDOW_MS
                } else {
                    ActiveCallWatch.LOW_SPEED_WINDOW_MS
                }
                while (isActive) {
                    delay(WATCHDOG_TICK_MS)
                    if (!shouldContinue() || terminalRef.get() != null) break
                    val now = SystemClock.elapsedRealtime()
                    val rateLimited = isRateLimited()
                    val watches = activeWatches.values.toList()

                    var speedSum = 0L
                    var speedCount = 0
                    for (w in watches) {
                        val bps = w.currentSpeedBps(now)
                        if (bps >= 0L) {
                            speedSum += bps
                            speedCount++
                        }
                    }
                    val peerAvgBps = if (speedCount > 0) speedSum / speedCount else 0L
                    val dynamicLowSpeedThreshold = if (speedCount >= 2 && peerAvgBps >= ActiveCallWatch.RELATIVE_MIN_PEER_AVG_BPS) {
                        ((peerAvgBps * 15L) / 100L).coerceIn(
                            ActiveCallWatch.HARD_FLOOR_LOW_SPEED_BPS,
                            ActiveCallWatch.RELATIVE_MAX_THRESHOLD_BPS
                        )
                    } else {
                        ActiveCallWatch.HARD_FLOOR_LOW_SPEED_BPS
                    }

                    var cancelledThisTick = 0
                    for (watch in watches) {
                        if (cancelledThisTick >= MAX_STALL_CANCELS_PER_TICK) break
                        val since = watch.waitingSinceElapsedMs.get()
                        val zeroByteStalled = since > 0L && (now - since) >= watch.timeoutMs
                        val lowSpeedStalled = !rateLimited && watch.checkLowSpeedStall(
                            nowElapsedMs = now,
                            thresholdBps = dynamicLowSpeedThreshold,
                            requiredDurationMs = lowSpeedWindowMs
                        )
                        if (zeroByteStalled || lowSpeedStalled) {
                            if (watch.stalled.compareAndSet(false, true)) {
                                cancelledThisTick++
                                RedactingLogger.w(
                                    TAG,
                                    "Stall watchdog cancelling segment ${watch.segmentIndex} (zeroByte=$zeroByteStalled, lowSpeed=$lowSpeedStalled, threshold=${dynamicLowSpeedThreshold}B/s)"
                                )
                                runCatching { watch.call.cancel() }
                            }
                        }
                    }
                }
            }

            var launchedInitial = 0
            repeat(granted) {
                val next = claimNextPending() ?: return@repeat
                launchedInitial++
                launchWorker(next, openedFile)
            }
            val unusedInitial = granted - launchedInitial
            if (unusedInitial > 0) {
                held.addAndGet(-unusedInitial)
                budget.release(config.downloadId, unusedInitial)
            }

            val splitter = scope.launch {
                var lastSampleAt = SystemClock.elapsedRealtime()
                var lastSampleBytes = bytesReported.get()
                var previousThroughput = 0L
                var rampedLastTick = false
                while (isActive && terminalRef.get() == null && shouldContinue()) {
                    delay(AUTO_RAMP_SAMPLE_MS)
                    val now = SystemClock.elapsedRealtime()
                    val currentBytes = bytesReported.get()
                    val elapsed = (now - lastSampleAt).coerceAtLeast(1L)
                    val throughput = ((currentBytes - lastSampleBytes).coerceAtLeast(0L) * 1_000L) / elapsed
                    val hadThroughputBaseline = previousThroughput > 0L
                    val throughputDroppedAfterRamp = rampedLastTick && hadThroughputBaseline &&
                            throughput < (previousThroughput * 85L) / 100L
                    val throughputImproved = throughput > 0L &&
                            (!hadThroughputBaseline || throughput > previousThroughput + previousThroughput / 20L)
                    lastSampleAt = now
                    lastSampleBytes = currentBytes
                    rampedLastTick = false

                    if (throughputDroppedAfterRamp) {
                        val steppedBack = (held.get() - 1).coerceAtLeast(2)
                        dynamicMaxConnections.set(steppedBack)
                        previousThroughput = throughput
                        continue
                    }
                    if (hostThrottled.get() || held.get() >= config.maxConnections) continue
                    if (throughput <= 0L) continue
                    if (!throughputImproved && hadThroughputBaseline) {
                        dynamicMaxConnections.set(held.get().coerceAtLeast(1))
                        previousThroughput = throughput
                        continue
                    }
                    previousThroughput = throughput
                    if (held.get() >= dynamicMaxConnections.get() &&
                        dynamicMaxConnections.get() < config.maxConnections
                    ) {
                        dynamicMaxConnections.incrementAndGet()
                    }
                    if (held.get() >= dynamicMaxConnections.get() ||
                        !budget.tryAcquireExtra(config.downloadId, config.maxConnections)
                    ) continue

                    var handedOff = false
                    try {
                        val work = stealOrClaimWork()
                        if (work != null) {
                            val nowHeld = held.incrementAndGet()
                            peakConnections.updateAndGet { maxOf(it, nowHeld) }
                            handedOff = true
                            rampedLastTick = true
                            launchWorker(work, openedFile)
                        }
                    } finally {
                        if (!handedOff) {
                            withContext(NonCancellable) { budget.release(config.downloadId, 1) }
                        }
                    }
                }
            }
            while (true) {
                val running = activeJobs.values.toList()
                if (running.isEmpty()) break
                running.joinAll()
            }
            stopWatcher.cancel()
            stallWatchdog.cancel()
            splitter.cancel()
        } finally {
            activeWatches.clear()
            activeCalls.cancelAll(config.downloadId)
            supervisor.cancel()
            withContext(NonCancellable) {

                handles.forEach { runCatching { segmentDao.updateProgress(it.rowId, it.currentByte) } }
                aggregator.unregisterSegments(config.downloadId)
                runCatching { file?.close() }
                held.set(0)
                budget.releaseAll(config.downloadId)
            }
        }

        if (!shouldContinue()) return@coroutineScope Outcome.Stopped
        terminalRef.get()?.let { return@coroutineScope it }

        val persisted = segmentDao.getForDownload(config.downloadId)
        val allDone = persisted.all { it.status == SegmentStatus.DONE || it.currentByte > it.endByte }
        val covers = SegmentPlanner.isContiguousCover(persisted, config.totalBytes)
        return@coroutineScope when {
            !allDone -> Outcome.Stopped
            !covers -> {
                RedactingLogger.e(TAG, "Segment coverage check failed for ${config.downloadId}")
                Outcome.Failed(
                    AppError(
                        ErrorClass.TRANSIENT,
                        "coverage_gap",
                        "The downloaded parts did not fit together. It will start again."
                    )
                )
            }
            else -> {
                hostProfiles.recordSuccess(config.host, peakConnections.get())
                Outcome.Completed
            }
        }
    }

    private suspend fun trySplit(downloadId: Long, donor: SegmentHandle): SegmentHandle? {
        return donor.boundaryLock.withLock {
            val originalEnd = donor.endByte
            val splitAt = SegmentPlanner.splitPoint(donor.currentByte, originalEnd) ?: return@withLock null

            val splitResult = segmentDao.splitSegmentAtomic(
                downloadId = downloadId,
                donorRowId = donor.rowId,
                donorIndex = donor.index,
                newDonorEnd = splitAt - 1,
                expectedDonorEnd = originalEnd,
                newStartByte = splitAt,
                newEndByte = originalEnd
            ) ?: return@withLock null

            donor.endByte = splitAt - 1
            RedactingLogger.d(TAG, "Split segment ${donor.index} at $splitAt into #${splitResult.index}")
            SegmentHandle(splitResult.newRowId, splitResult.index, splitAt, originalEnd, splitAt)
        }
    }
    private companion object {
        const val TAG = "SegmentedTransfer"
        const val MAX_SEGMENT_ATTEMPTS = 8
        const val MAX_CONSECUTIVE_STALLS = 6
        const val MAX_TOTAL_SEGMENTS = 64
        const val WATCHDOG_TICK_MS = 1_000L
        const val MAX_STALL_CANCELS_PER_TICK = 3
        const val AUTO_RAMP_SAMPLE_MS = 1_500L
    }
}
