package com.udm.download

import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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

class StagingIoException(
    val isNoSpace: Boolean,
    cause: Throwable
) : IOException(cause.message, cause)

internal fun isNoSpaceError(throwable: Throwable): Boolean {
    var cur: Throwable? = throwable
    var depth = 0
    while (cur != null && depth < 8) {
        if (cur is ErrnoException && cur.errno == OsConstants.ENOSPC) return true
        val msg = cur.message
        if (!msg.isNullOrBlank() && (
                    msg.contains("ENOSPC", ignoreCase = true) ||
                            msg.contains("no space", ignoreCase = true) ||
                            msg.contains("not enough space", ignoreCase = true)
                    )
        ) {
            return true
        }
        cur = cur.cause
        depth++
    }
    return false
}

internal fun computeAlignedResumeStart(segmentStart: Long, currentByte: Long): Long? {
    if (currentByte <= segmentStart) return null
    val align = SegmentPlanner.LARGE_ALIGNMENT
    val candidate = if (currentByte % align == 0L) {
        currentByte - align
    } else {
        (currentByte / align) * align
    }
    return candidate.takeIf { it >= segmentStart && it < currentByte }
}

@Singleton
class ActiveTransferRegistry @Inject constructor() {
    private data class TrackedCall(
        val call: Call,
        val leaseToken: String?
    )

    private val callsByDownload = ConcurrentHashMap<Long, CopyOnWriteArrayList<TrackedCall>>()
    private val activeLeaseByDownload = ConcurrentHashMap<Long, String>()

    fun beginLease(downloadId: Long, leaseToken: String) {
        activeLeaseByDownload[downloadId] = leaseToken
    }

    fun endLease(downloadId: Long, leaseToken: String) {
        activeLeaseByDownload.remove(downloadId, leaseToken)
    }

    fun currentLease(downloadId: Long): String? = activeLeaseByDownload[downloadId]

    fun register(downloadId: Long, call: Call) {
        callsByDownload.compute(downloadId) { _, existing ->
            val leaseToken = activeLeaseByDownload[downloadId]
            (existing ?: CopyOnWriteArrayList()).apply { add(TrackedCall(call, leaseToken)) }
        }
    }

    fun unregister(downloadId: Long, call: Call) {
        callsByDownload.computeIfPresent(downloadId) { _, list ->
            for (entry in list) {
                if (entry.call === call) {
                    list.remove(entry)
                }
            }
            if (list.isEmpty()) null else list
        }
    }

    fun cancelForLease(downloadId: Long, leaseToken: String) {
        val toCancel = ArrayList<Call>()
        callsByDownload.computeIfPresent(downloadId) { _, list ->
            for (entry in list) {
                if (entry.leaseToken == leaseToken) {
                    toCancel.add(entry.call)
                    list.remove(entry)
                }
            }
            if (list.isEmpty()) null else list
        }
        toCancel.forEach { call -> runCatching { call.cancel() } }
    }

    fun cancelAll(downloadId: Long) {
        val list = callsByDownload.remove(downloadId) ?: return
        list.forEach { entry -> runCatching { entry.call.cancel() } }
    }
}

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
    const val LARGE_FILE_ALIGNMENT_THRESHOLD = 32L * 1024 * 1024
    const val LARGE_ALIGNMENT = 4L * 1024 * 1024
    const val LARGE_MIN_SPLIT_CHUNK_BYTES = 4L * 1024 * 1024

    fun alignmentFor(totalBytes: Long): Long =
        if (totalBytes >= LARGE_FILE_ALIGNMENT_THRESHOLD) LARGE_ALIGNMENT else ALIGNMENT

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
        val alignment = alignmentFor(totalBytes)
        val maxAlignedCount = if (totalBytes >= LARGE_FILE_ALIGNMENT_THRESHOLD) {
            (totalBytes / LARGE_ALIGNMENT).toInt().coerceAtLeast(1)
        } else {
            connections.coerceAtLeast(1)
        }
        val count = connections.coerceAtLeast(1).coerceAtMost(maxAlignedCount)
        if (count == 1) return listOf(Range(0, 0, totalBytes - 1))

        val nominal = totalBytes / count
        val ranges = ArrayList<Range>(count)
        var start = 0L
        for (i in 0 until count) {
            val isLast = i == count - 1
            val rawEnd = if (isLast) {
                totalBytes - 1
            } else {
                val alignedNext = alignTo(start + nominal, alignment)
                val nextStart = if (alignedNext <= start) start + alignment else alignedNext
                nextStart - 1
            }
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

    fun splitPoint(currentByte: Long, endByte: Long, totalBytes: Long = 0L): Long? {
        val useLarge = totalBytes >= LARGE_FILE_ALIGNMENT_THRESHOLD
        val alignment = if (useLarge) LARGE_ALIGNMENT else ALIGNMENT
        val minChunk = if (useLarge) LARGE_MIN_SPLIT_CHUNK_BYTES else MIN_SPLIT_CHUNK_BYTES
        val remaining = endByte - currentByte + 1
        if (remaining < minChunk * 2) return null
        var candidate = alignTo(currentByte + remaining / 2, alignment)
        if (candidate < currentByte + minChunk) {
            candidate += alignment
        }
        if (candidate < currentByte + minChunk) return null
        if (candidate > endByte - minChunk + 1) return null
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

    private fun alignTo(value: Long, alignment: Long): Long = (value / alignment) * alignment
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
        try {
            val buffer = ByteBuffer.wrap(data, 0, length)
            var pos = position
            while (buffer.hasRemaining()) {
                val written = channel.write(buffer, pos)
                if (written <= 0) {
                    throw IOException("Zero-byte write to staging file at $pos")
                }
                pos += written
            }
        } catch (e: StagingIoException) {
            throw e
        } catch (e: IOException) {
            throw StagingIoException(isNoSpaceError(e), e)
        }
    }

    fun readAt(position: Long, dest: ByteArray, length: Int): Int {
        try {
            val buffer = ByteBuffer.wrap(dest, 0, length)
            var pos = position
            var totalRead = 0
            while (buffer.hasRemaining()) {
                val n = channel.read(buffer, pos)
                if (n <= 0) break
                pos += n
                totalRead += n
            }
            return totalRead
        } catch (e: StagingIoException) {
            throw e
        } catch (e: IOException) {
            throw StagingIoException(isNoSpaceError(e), e)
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

    fun peekDirtyCheckpoint(): Long? {
        val current = _currentByte.get()
        val prev = lastCheckpointedByte.get()
        return if (current > prev) current else null
    }

    fun ackCheckpointed(byte: Long) {
        lastCheckpointedByte.updateAndGet { prev -> maxOf(prev, byte) }
    }

    fun consumeDirtyCheckpoint(): Long? {
        val current = _currentByte.get()
        val prev = lastCheckpointedByte.get()
        if (current <= prev) return null
        lastCheckpointedByte.updateAndGet { maxOf(it, current) }
        return current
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
        const val STALL_CONNECT_TIMEOUT_MS = 15_000L
        const val STALL_READ_TIMEOUT_MS = 18_000L
        const val LOW_SPEED_WINDOW_MS = 15_000L

        const val VPN_CONNECT_TIMEOUT_MS = 20_000L
        const val VPN_READ_TIMEOUT_MS = 25_000L
        const val VPN_LOW_SPEED_WINDOW_MS = 20_000L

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
        data class OverlapMismatch(val alignedRecoveryAttempted: Boolean) : Outcome
        data class Incompatible(val reason: String) : Outcome
        data class Failed(val error: AppError, val madeProgress: Boolean = false) : Outcome
    }

    private sealed interface EchoCheck {
        data class Valid(val echoStart: Long, val echoEnd: Long) : EchoCheck
        data class Invalid(val reason: String) : EchoCheck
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
        forceFreshConnection: Boolean = false,
        alignResumeToSlice: Boolean = false
    ): Outcome {
        val (rangeStart, rangeEnd) = handle.boundaryLock.withLock {
            handle.currentByte to handle.endByte
        }
        if (rangeStart > rangeEnd) return Outcome.Completed
        if (!shouldContinue()) return Outcome.Stopped

        val requestStart: Long
        val alignedAttempted: Boolean
        if (rangeStart <= handle.startByte) {
            requestStart = rangeStart
            alignedAttempted = false
        } else if (alignResumeToSlice) {
            val alignedStart = computeAlignedResumeStart(handle.startByte, rangeStart)
                ?: return Outcome.Incompatible("range_overlap_mismatch")
            requestStart = alignedStart
            alignedAttempted = true
        } else {
            val availableBack = (rangeStart - handle.startByte).coerceAtLeast(0L)
            val overlapLen = minOf(OVERLAP_VERIFY_BYTES.toLong(), availableBack)
            requestStart = rangeStart - overlapLen
            alignedAttempted = false
        }
        val verifySkipTotal = (rangeStart - requestStart).coerceAtLeast(0L)

        val request = Request.Builder()
            .url(config.url)
            .apply {
                config.extraHeaders.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true) &&
                        !k.equals("If-Range", ignoreCase = true) &&
                        !k.equals("Accept-Encoding", ignoreCase = true) &&
                        !k.equals("Connection", ignoreCase = true)
                    ) {
                        header(k, v)
                    }
                }
                if (forceFreshConnection) header("Connection", "close")
                config.ifRangeValidator?.let { header("If-Range", it) }
            }
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=$requestStart-$rangeEnd")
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
                        val checked = validateEcho(
                            header = echo,
                            expectedStart = requestStart,
                            minAcceptableEnd = rangeStart,
                            contentLength = resp.body?.contentLength() ?: -1L
                        )
                        val validEcho = when (checked) {
                            is EchoCheck.Invalid -> return Outcome.Incompatible(checked.reason)
                            is EchoCheck.Valid -> checked
                        }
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
                            buffer = reusableBuffer,
                            requestStart = requestStart,
                            writeStart = rangeStart,
                            verifySkipTotal = verifySkipTotal,
                            expectedStreamLength = validEcho.echoEnd - validEcho.echoStart + 1,
                            alignedRecoveryAttempted = alignedAttempted
                        )
                    }
                }
            }
        } catch (e: CleartextPolicyException) {
            Outcome.Failed(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
        } catch (e: StagingIoException) {
            RedactingLogger.e(TAG, "Segment ${handle.index} storage IO (noSpace=${e.isNoSpace})")
            Outcome.Failed(
                AppError(
                    ErrorClass.STORAGE,
                    if (e.isNoSpace) "no_space" else "storage_io",
                    if (e.isNoSpace) "Not enough free space to write the download." else "Could not write downloaded data to storage."
                ),
                madeProgress = false
            )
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

    private fun validateEcho(
        header: String,
        expectedStart: Long,
        minAcceptableEnd: Long,
        contentLength: Long
    ): EchoCheck {
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes", ignoreCase = true)) {
            return EchoCheck.Invalid("unsupported Content-Range unit")
        }
        val spec = trimmed.substring(5).trim()
        val rangePart = spec.substringBefore('/')
        val totalPart = spec.substringAfter('/', "")
        val echoStart = rangePart.substringBefore('-').trim().toLongOrNull()
            ?: return EchoCheck.Invalid("unparseable Content-Range")
        if (echoStart != expectedStart) {
            return EchoCheck.Invalid("Content-Range start $echoStart != requested $expectedStart")
        }
        val echoEnd = rangePart.substringAfter('-', "").trim().toLongOrNull()
            ?: return EchoCheck.Invalid("unparseable Content-Range end")
        if (echoEnd < echoStart || echoEnd < minAcceptableEnd || echoEnd >= config.totalBytes) {
            return EchoCheck.Invalid("invalid Content-Range end $echoEnd")
        }
        val echoTotal = totalPart.trim().takeIf { it.isNotEmpty() && it != "*" }?.toLongOrNull()
        if (echoTotal != null && echoTotal != config.totalBytes) {
            return EchoCheck.Invalid("resource size changed: $echoTotal != ${config.totalBytes}")
        }
        val expectedBodyLen = echoEnd - echoStart + 1
        if (contentLength >= 0L && contentLength != expectedBodyLen) {
            return EchoCheck.Invalid("Content-Length $contentLength != Content-Range length $expectedBodyLen")
        }
        return EchoCheck.Valid(echoStart = echoStart, echoEnd = echoEnd)
    }

    private fun validateHeaders(response: Response): String? {
        val contentEncoding = response.header("Content-Encoding")?.trim()
        if (!contentEncoding.isNullOrEmpty() && !contentEncoding.equals("identity", ignoreCase = true)) {
            return "Unexpected Content-Encoding on 206: $contentEncoding"
        }
        val expectedETag = config.expectedETag?.trim()?.takeIf { it.isNotEmpty() }
        val respETag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
        val bothStrongETags = expectedETag != null && respETag != null &&
                !expectedETag.startsWith("W/", ignoreCase = true) &&
                !respETag.startsWith("W/", ignoreCase = true)
        if (bothStrongETags && respETag != expectedETag) {
            return "Strong ETag changed mid-transfer"
        }
        if (!bothStrongETags) {
            val expectedLastMod = config.expectedLastModified?.trim()?.takeIf { it.isNotEmpty() }
            val respLastMod = response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
            if (expectedLastMod != null && respLastMod != null && respLastMod != expectedLastMod) {
                return "Last-Modified changed mid-transfer"
            }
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
        buffer: ByteArray,
        requestStart: Long,
        writeStart: Long,
        verifySkipTotal: Long,
        expectedStreamLength: Long,
        alignedRecoveryAttempted: Boolean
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
        var pendingWriteStart = writeStart
        var buffered = 0
        var streamBytesReceived = 0L
        var hitEof = false
        var windowStartMs = SystemClock.elapsedRealtime()
        var lastFlushMs = windowStartMs
        var windowBytes = 0L

        suspend fun flushPending(now: Long): Boolean {
            if (buffered <= 0) return false
            val count = buffered
            buffered = 0
            lastFlushMs = now
            val (toWrite, clipped) = handle.boundaryLock.withLock {
                val maxAllowed = (handle.endByte - pendingWriteStart + 1).coerceAtLeast(0L)
                val writable = minOf(count.toLong(), maxAllowed).toInt()
                if (writable > 0) {
                    file.writeAt(pendingWriteStart, buffer, writable)
                    handle.advance(writable)
                    pendingWriteStart += writable
                }
                writable to (writable < count)
            }
            if (toWrite > 0) {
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
            return clipped
        }

        body.byteStream().use { input ->
            if (verifySkipTotal > 0L) {
                val verifyDiskBuf = ByteArray(OVERLAP_VERIFY_CHUNK_BYTES)
                var verifiedOffset = 0L
                while (verifiedOffset < verifySkipTotal) {
                    coroutineContext.ensureActive()
                    if (!shouldContinue()) return Outcome.Stopped
                    val want = minOf(buffer.size.toLong(), verifySkipTotal - verifiedOffset).toInt()
                    watch.beginNetworkWait(stallReadTimeoutMs)
                    val read = try {
                        input.read(buffer, 0, want)
                    } finally {
                        watch.endNetworkWait()
                    }
                    if (read == -1) {
                        return Outcome.Failed(
                            AppError(
                                ErrorClass.TRANSIENT,
                                "segment_short",
                                "The server closed the connection during overlap verification."
                            ),
                            madeProgress = false
                        )
                    }
                    if (!shouldContinue()) return Outcome.Stopped
                    if (watch.stalled.get()) return Outcome.Stalled(madeProgressFlag.get())
                    watch.recordStreamBytes(read)
                    rate(read)
                    if (!shouldContinue()) return Outcome.Stopped

                    var checkedInRead = 0
                    while (checkedInRead < read) {
                        val chunkLen = minOf(verifyDiskBuf.size, read - checkedInRead)
                        val diskPos = requestStart + verifiedOffset + checkedInRead
                        val diskRead = file.readAt(diskPos, verifyDiskBuf, chunkLen)
                        if (diskRead != chunkLen) {
                            runCatching { call.cancel() }
                            return Outcome.Failed(
                                AppError(
                                    ErrorClass.STORAGE,
                                    "staging_overlap_unreadable",
                                    "Could not read local staging file for overlap verification."
                                ),
                                madeProgress = false
                            )
                        }
                        for (i in 0 until chunkLen) {
                            if (buffer[checkedInRead + i] != verifyDiskBuf[i]) {
                                runCatching { call.cancel() }
                                return Outcome.OverlapMismatch(alignedRecoveryAttempted)
                            }
                        }
                        checkedInRead += chunkLen
                    }
                    verifiedOffset += read
                    streamBytesReceived += read
                }
            }

            while (true) {
                coroutineContext.ensureActive()
                if (!shouldContinue()) {
                    if (buffered > 0) withContext(NonCancellable) { flushPending(SystemClock.elapsedRealtime()) }
                    return Outcome.Stopped
                }

                val roomAfterBuffered = handle.endByte - (pendingWriteStart + buffered) + 1
                if (roomAfterBuffered <= 0L) {
                    flushPending(SystemClock.elapsedRealtime())
                    if (expectedStreamLength <= 0L || streamBytesReceived != expectedStreamLength) {
                        runCatching { call.cancel() }
                    }
                    break
                }

                val freeInBuffer = buffer.size - buffered
                val allowed = minOf(roomAfterBuffered, freeInBuffer.toLong()).toInt()
                if (allowed <= 0) {
                    val clipped = flushPending(SystemClock.elapsedRealtime())
                    if (clipped) {
                        if (expectedStreamLength <= 0L || streamBytesReceived != expectedStreamLength) {
                            runCatching { call.cancel() }
                        }
                        break
                    }
                    continue
                }

                watch.beginNetworkWait(stallReadTimeoutMs)
                val read = try {
                    input.read(buffer, buffered, allowed)
                } catch (io: IOException) {
                    if (buffered > 0) {
                        try {
                            withContext(NonCancellable) { flushPending(SystemClock.elapsedRealtime()) }
                        } catch (storageErr: StagingIoException) {
                            throw storageErr
                        } catch (_: Throwable) {
                            // Preserve original network IOException
                        }
                    }
                    throw io
                } finally {
                    watch.endNetworkWait()
                }

                if (read == -1) {
                    hitEof = true
                    if (buffered > 0) flushPending(SystemClock.elapsedRealtime())
                    break
                }
                if (!shouldContinue()) {
                    if (buffered > 0) withContext(NonCancellable) { flushPending(SystemClock.elapsedRealtime()) }
                    return Outcome.Stopped
                }
                if (watch.stalled.get()) {
                    if (buffered > 0) withContext(NonCancellable) { flushPending(SystemClock.elapsedRealtime()) }
                    return Outcome.Stalled(madeProgressFlag.get())
                }
                watch.recordStreamBytes(read)
                rate(read)
                if (!shouldContinue()) {
                    if (buffered > 0) withContext(NonCancellable) { flushPending(SystemClock.elapsedRealtime()) }
                    return Outcome.Stopped
                }

                buffered += read
                streamBytesReceived += read
                val now = SystemClock.elapsedRealtime()
                val reachedEnd = (pendingWriteStart + buffered) > handle.endByte
                if (buffered >= buffer.size || reachedEnd || (now - lastFlushMs) >= FLUSH_INTERVAL_MS) {
                    val clipped = flushPending(now)
                    if (clipped || reachedEnd) {
                        if (expectedStreamLength <= 0L || streamBytesReceived != expectedStreamLength) {
                            runCatching { call.cancel() }
                        }
                        break
                    }
                }
            }
        }

        val completed = handle.boundaryLock.withLock { handle.isComplete }
        val streamShort = hitEof && expectedStreamLength > 0L && streamBytesReceived < expectedStreamLength
        return when {
            !shouldContinue() -> Outcome.Stopped
            completed -> Outcome.Completed
            watch.stalled.get() -> Outcome.Stalled(madeProgressFlag.get())
            streamShort -> Outcome.Failed(
                AppError(
                    ErrorClass.TRANSIENT,
                    "segment_short",
                    "The server closed the connection before the range finished."
                ),
                madeProgress = madeProgressFlag.get()
            )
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
        private const val OVERLAP_VERIFY_BYTES = 4096
        private const val OVERLAP_VERIFY_CHUNK_BYTES = 64 * 1024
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
        val originHost: String = host,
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
        val runLeaseToken = activeCalls.currentLease(config.downloadId)
        val activeWatches = ConcurrentHashMap<Long, ActiveCallWatch>()
        fun cancelOwnCalls() {
            activeWatches.values.forEach { watch -> runCatching { watch.call.cancel() } }
            if (runLeaseToken != null) {
                activeCalls.cancelForLease(config.downloadId, runLeaseToken)
            } else {
                activeCalls.cancelAll(config.downloadId)
            }
        }

        val terminalRef = AtomicReference<Outcome?>(null)
        fun recordTerminal(value: Outcome) {
            if (terminalRef.compareAndSet(null, value)) {
                cancelOwnCalls()
            }
        }

        fun evictHosts() {
            if (config.host.isNotBlank()) CachingDns.evict(config.host)
            if (config.originHost.isNotBlank() && !config.originHost.equals(config.host, ignoreCase = true)) {
                CachingDns.evict(config.originHost)
            }
        }

        fun tryRelinquishSlot(targetMax: Int): Boolean {
            val floor = targetMax.coerceAtLeast(1)
            while (true) {
                val cur = held.get()
                if (cur <= floor) return false
                if (held.compareAndSet(cur, cur - 1)) return true
            }
        }

        val workerIdSeq = AtomicLong(0L)
        val activeJobs = ConcurrentHashMap<Long, Job>()
        val splitMutex = Mutex()
        val shuttingDown = AtomicBoolean(false)
        val preferAlignedResume = AtomicBoolean(false)
        val dynamicMaxConnections = AtomicInteger(config.desiredConnections)
        val maxSegments = (config.maxConnections * 8).coerceIn(16, MAX_TOTAL_SEGMENTS)
        val bytesReported = AtomicLong(0L)
        val hostThrottled = AtomicBoolean(false)
        val supervisor = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + supervisor + dispatchers.transfer)

        fun claimNextPending(): SegmentHandle? =
            handles.firstOrNull { !it.isComplete && it.tryClaim() }

        suspend fun stealOrClaimWorkLocked(): SegmentHandle? {
            if (shuttingDown.get()) return null
            claimNextPending()?.let { return it }
            if (handles.size >= maxSegments) return null
            val now = SystemClock.elapsedRealtime()
            val candidates = handles
                .filter { !it.isComplete && it.remaining >= SegmentPlanner.MIN_SPLIT_CHUNK_BYTES * 2 }
                .sortedByDescending { it.estimatedRemainingMs(now) }
            for (donor in candidates) {
                val stolen = trySplit(config.downloadId, donor, config.totalBytes)
                if (stolen != null && stolen.tryClaim()) {
                    handles += stolen
                    return stolen
                }
            }
            return null
        }

        fun launchWorker(initialHandle: SegmentHandle, stagingHandle: PositionedStagingFile) {
            val workerId = workerIdSeq.incrementAndGet()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val workerBuffer = ByteArray(SegmentWorker.WRITE_BUFFER_BYTES)
                var heldDecremented = false
                var budgetReleased = false
                try {
                    var currentHandle: SegmentHandle? = initialHandle
                    while (isActive && currentHandle != null && terminalRef.get() == null && !shuttingDown.get()) {
                        val handle = currentHandle
                        var attempt = 0
                        var consecutiveStalls = 0
                        var alignNextResume = false
                        var completedSegment = false

                        while (isActive && !handle.isComplete && terminalRef.get() == null && !shuttingDown.get()) {
                            if (!shouldContinue()) {
                                recordTerminal(Outcome.Stopped)
                                return@launch
                            }
                            val useAligned = alignNextResume || (
                                    preferAlignedResume.get() &&
                                            computeAlignedResumeStart(handle.startByte, handle.currentByte) != null
                                    )
                            val outcome = SegmentWorker(effectiveClient, activeCalls, workerConfig).run(
                                handle = handle,
                                file = stagingHandle,
                                rate = rate,
                                shouldContinue = { shouldContinue() && terminalRef.get() == null && !shuttingDown.get() },
                                onProgress = { delta ->
                                    bytesReported.addAndGet(delta.toLong())
                                    aggregator.reportDelta(config.downloadId, delta.toLong())
                                },
                                onWatchStart = { watch -> activeWatches[watch.id] = watch },
                                onWatchEnd = { watch -> activeWatches.remove(watch.id) },
                                reusableBuffer = workerBuffer,
                                forceFreshConnection = attempt > 0 || consecutiveStalls > 0 || useAligned,
                                alignResumeToSlice = useAligned
                            )
                            when (outcome) {
                                SegmentWorker.Outcome.Completed -> {
                                    if (useAligned && alignNextResume) {
                                        preferAlignedResume.set(true)
                                    }
                                    alignNextResume = false
                                    withContext(NonCancellable) {
                                        segmentDao.markDone(handle.rowId, handle.currentByte)
                                    }
                                    completedSegment = true
                                    break
                                }
                                SegmentWorker.Outcome.Stopped -> {
                                    alignNextResume = false
                                    withContext(NonCancellable) {
                                        segmentDao.updateProgress(handle.rowId, handle.currentByte)
                                    }
                                    recordTerminal(Outcome.Stopped)
                                    return@launch
                                }
                                is SegmentWorker.Outcome.OverlapMismatch -> {
                                    withContext(NonCancellable) {
                                        segmentDao.updateProgress(handle.rowId, handle.currentByte)
                                    }
                                    if (!shouldContinue()) {
                                        recordTerminal(Outcome.Stopped)
                                        return@launch
                                    }
                                    val current = handle.currentByte
                                    val alignedStart = computeAlignedResumeStart(handle.startByte, current)
                                    val canTryAligned = !outcome.alignedRecoveryAttempted && alignedStart != null
                                    if (canTryAligned) {
                                        RedactingLogger.w(
                                            TAG,
                                            "Overlap mismatch on segment ${handle.index} at $current; retrying from 4MB boundary $alignedStart"
                                        )
                                        alignNextResume = true
                                        evictHosts()
                                        delay(250L)
                                    } else {
                                        RedactingLogger.e(
                                            TAG,
                                            "Range overlap mismatch on segment ${handle.index} at $current; abandoning segmentation"
                                        )
                                        recordTerminal(Outcome.Incompatible("range_overlap_mismatch"))
                                        return@launch
                                    }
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
                                        if (useAligned && alignNextResume) {
                                            preferAlignedResume.set(true)
                                        }
                                        consecutiveStalls = 0
                                        attempt = 0
                                        alignNextResume = false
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
                                    evictHosts()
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
                                        val relinquished = splitMutex.withLock {
                                            if (tryRelinquishSlot(reducedCap)) {
                                                handle.releaseClaim()
                                                true
                                            } else {
                                                false
                                            }
                                        }
                                        if (relinquished) {
                                            heldDecremented = true
                                            return@launch
                                        }
                                    }
                                    if (outcome.madeProgress) {
                                        if (useAligned && alignNextResume) {
                                            preferAlignedResume.set(true)
                                        }
                                        attempt = 0
                                        consecutiveStalls = 0
                                        alignNextResume = false
                                    } else {
                                        attempt++
                                    }
                                    if (outcome.error.errorClass != ErrorClass.TRANSIENT || attempt >= MAX_SEGMENT_ATTEMPTS) {
                                        recordTerminal(Outcome.Failed(outcome.error))
                                        return@launch
                                    }
                                    evictHosts()
                                    val backoffMs = (750L * attempt * attempt).coerceAtMost(8_000L) + (0..400).random()
                                    delay(backoffMs)
                                }
                            }
                        }

                        if (!completedSegment && handle.isComplete) {
                            withContext(NonCancellable) {
                                segmentDao.markDone(handle.rowId, handle.currentByte)
                            }
                        }

                        if (terminalRef.get() != null || !shouldContinue() || shuttingDown.get()) break
                        if (tryRelinquishSlot(dynamicMaxConnections.get())) {
                            heldDecremented = true
                            break
                        }
                        currentHandle = splitMutex.withLock {
                            val stolen = stealOrClaimWorkLocked()
                            if (stolen == null && held.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                                heldDecremented = true
                            }
                            stolen
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        val shouldRelease = if (heldDecremented) {
                            true
                        } else {
                            held.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
                        }
                        if (shouldRelease && !budgetReleased) {
                            budgetReleased = true
                            budget.release(config.downloadId, 1)
                        }
                    }
                    activeJobs.remove(workerId)
                }
            }
            activeJobs[workerId] = job
            job.invokeOnCompletion { activeJobs.remove(workerId, job) }
            job.start()
        }

        var stopWatcher: Job? = null
        var stallWatchdog: Job? = null
        var splitter: Job? = null

        try {
            val openedFile = try {
                PositionedStagingFile(stagingFile, preallocateTo = config.totalBytes)
            } catch (e: IOException) {
                val noSpace = isNoSpaceError(e)
                return@coroutineScope Outcome.Failed(
                    AppError(
                        ErrorClass.STORAGE,
                        if (noSpace) "no_space" else "storage_io",
                        if (noSpace) "Not enough free space to open the download." else "Could not open staging file."
                    )
                )
            }
            file = openedFile

            stopWatcher = scope.launch {
                while (isActive) {
                    if (!shouldContinue()) {
                        cancelOwnCalls()
                        supervisor.cancelChildren()
                        break
                    }
                    if (terminalRef.get() != null) {
                        cancelOwnCalls()
                        break
                    }
                    delay(100L)
                }
            }
            stallWatchdog = scope.launch {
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
            splitMutex.withLock {
                repeat(granted) {
                    val next = claimNextPending() ?: return@repeat
                    launchedInitial++
                    launchWorker(next, openedFile)
                }
            }
            val unusedInitial = granted - launchedInitial
            if (unusedInitial > 0) {
                held.addAndGet(-unusedInitial)
                budget.release(config.downloadId, unusedInitial)
            }

            splitter = scope.launch {
                var lastSampleAt = SystemClock.elapsedRealtime()
                var lastSampleBytes = bytesReported.get()
                var previousThroughput = 0L
                var rampedLastTick = false
                while (isActive && terminalRef.get() == null && shouldContinue() && !shuttingDown.get()) {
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

                    if (hostThrottled.get()) {
                        previousThroughput = throughput
                        continue
                    }
                    if (throughputDroppedAfterRamp) {
                        val steppedBack = (held.get() - 1).coerceAtLeast(2)
                        dynamicMaxConnections.updateAndGet { cur -> minOf(cur, steppedBack) }
                        previousThroughput = throughput
                        continue
                    }
                    if (held.get() >= config.maxConnections) continue
                    if (throughput <= 0L) continue
                    if (!throughputImproved && hadThroughputBaseline) {
                        val cap = held.get().coerceAtLeast(1)
                        dynamicMaxConnections.updateAndGet { cur -> minOf(cur, cap) }
                        previousThroughput = throughput
                        continue
                    }
                    previousThroughput = throughput
                    if (held.get() >= dynamicMaxConnections.get() &&
                        dynamicMaxConnections.get() < config.maxConnections
                    ) {
                        dynamicMaxConnections.updateAndGet { cur ->
                            if (hostThrottled.get() || cur >= config.maxConnections) cur else cur + 1
                        }
                    }
                    if (hostThrottled.get() ||
                        held.get() >= dynamicMaxConnections.get() ||
                        !budget.tryAcquireExtra(config.downloadId, config.maxConnections)
                    ) continue

                    var handedOff = false
                    try {
                        splitMutex.withLock {
                            if (!shuttingDown.get() && terminalRef.get() == null && shouldContinue()) {
                                val work = stealOrClaimWorkLocked()
                                if (work != null) {
                                    val nowHeld = held.incrementAndGet()
                                    peakConnections.updateAndGet { maxOf(it, nowHeld) }
                                    handedOff = true
                                    rampedLastTick = true
                                    launchWorker(work, openedFile)
                                }
                            }
                        }
                    } finally {
                        if (!handedOff) {
                            withContext(NonCancellable) { budget.release(config.downloadId, 1) }
                        }
                    }
                }
            }

            while (true) {
                val running = splitMutex.withLock {
                    val snapshot = activeJobs.values.toList()
                    if (snapshot.isEmpty()) {
                        shuttingDown.set(true)
                    }
                    snapshot
                }
                if (running.isEmpty()) break
                running.joinAll()
            }
            stopWatcher.cancel()
            stallWatchdog.cancel()
            splitter.cancel()
            withContext(NonCancellable) {
                runCatching { splitter.join() }
                runCatching { stallWatchdog.join() }
                runCatching { stopWatcher.join() }
            }
        } finally {
            shuttingDown.set(true)
            cancelOwnCalls()
            activeWatches.clear()
            supervisor.cancel()
            withContext(NonCancellable) {
                withTimeoutOrNull(WORKER_DRAIN_TIMEOUT_MS) {
                    runCatching { splitter?.join() }
                    runCatching { stallWatchdog?.join() }
                    runCatching { stopWatcher?.join() }
                    while (true) {
                        val remainingWorkers = activeJobs.values.toList()
                        if (remainingWorkers.isEmpty()) break
                        remainingWorkers.joinAll()
                    }
                }
                handles.forEach { runCatching { segmentDao.updateProgress(it.rowId, it.currentByte) } }
                aggregator.flushAndUnregisterSegments(config.downloadId)
                runCatching { file?.close() }
                held.set(0)
                budget.releaseAll(config.downloadId)
            }
        }

        if (!shouldContinue()) return@coroutineScope Outcome.Stopped
        terminalRef.get()?.let { return@coroutineScope it }

        val persisted = segmentDao.getForDownload(config.downloadId)
        val allDone = persisted.isNotEmpty() &&
                persisted.all { it.status == SegmentStatus.DONE && it.currentByte == it.endByte + 1 }
        val covers = SegmentPlanner.isContiguousCover(persisted, config.totalBytes)
        return@coroutineScope when {
            !allDone -> {
                RedactingLogger.w(TAG, "Incomplete segments after worker drain for ${config.downloadId}")
                Outcome.Failed(
                    AppError(
                        ErrorClass.TRANSIENT,
                        "segments_incomplete",
                        "Download segments did not finish completely."
                    )
                )
            }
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

    private suspend fun trySplit(downloadId: Long, donor: SegmentHandle, totalBytes: Long): SegmentHandle? {
        return donor.boundaryLock.withLock {
            val originalEnd = donor.endByte
            val current = donor.currentByte
            val splitAt = SegmentPlanner.splitPoint(current, originalEnd, totalBytes) ?: return@withLock null

            segmentDao.updateProgress(donor.rowId, current)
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
        const val WORKER_DRAIN_TIMEOUT_MS = 2_000L
    }
}