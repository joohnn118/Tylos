package com.udm.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.udm.common.*
import com.udm.network.AllowHttpTag
import com.udm.network.CachingDns
import com.udm.network.CapabilityProber
import com.udm.network.CleartextPolicyException
import com.udm.network.SegmentedHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

sealed interface TransferOutcome {
    data object Completed : TransferOutcome
    data object Paused : TransferOutcome
    data object Restarted : TransferOutcome
    data class Failed(val error: AppError) : TransferOutcome
}

@Singleton
class SingleConnectionTransfer @Inject constructor(
    @SegmentedHttpClient private val client: OkHttpClient,
    private val activeCalls: ActiveTransferRegistry,
    private val budget: ConnectionBudget
) {
    data class Config(
        val downloadId: Long,
        val url: String,
        val allowInsecureHttp: Boolean,
        val validator: String?,
        val supportsRange: Boolean,
        val extraHeaders: Map<String, String>,
        val expectedETag: String? = null,
        val expectedLastModified: String? = null,
        val isVpnActive: Boolean = false
    )

    private sealed interface AttemptResult {
        data class Final(val outcome: TransferOutcome) : AttemptResult
        data object ContinueSlice : AttemptResult
        data class OverlapMismatch(val alignedAttempted: Boolean) : AttemptResult
        data class Retryable(val error: AppError, val wasStall: Boolean = false) : AttemptResult
    }

    suspend fun runSuspend(
        config: Config,
        raf: RandomAccessFile,
        startBytes: Long,
        acquireRate: suspend (Int) -> Unit,
        shouldContinue: () -> Boolean,
        onBytes: (Long) -> Unit,
        rafMutex: Mutex? = null,
        clientOverride: OkHttpClient? = null,
        isRateLimited: () -> Boolean = { false }
    ): TransferOutcome {
        if (!shouldContinue()) return TransferOutcome.Paused

        val effectiveClient = clientOverride ?: client
        budget.acquireBase(config.downloadId)
        val buffer = ByteArray(WRITE_BUFFER_BYTES)
        var written = if (config.supportsRange && startBytes > 0L) startBytes else 0L
        val writtenAtomic = AtomicLong(written)
        var consecutiveTransientErrors = 0
        var consecutiveStalls = 0
        var alignNextResume = false
        var preferAlignedResume = false

        return try {
            while (shouldContinue() && coroutineContext.isActive) {
                val attemptStart = written
                val effectiveStart = if (config.supportsRange && written > 0L) written else 0L
                val alignedCandidate = if (effectiveStart > 0L) {
                    computeAlignedResumeStart(0L, effectiveStart)
                } else {
                    null
                }
                val useAligned = effectiveStart > 0L &&
                        alignedCandidate != null &&
                        (alignNextResume || preferAlignedResume)
                val requestStart = when {
                    effectiveStart <= 0L -> 0L
                    useAligned -> alignedCandidate!!
                    else -> (effectiveStart - OVERLAP_VERIFY_BYTES).coerceAtLeast(0L)
                }
                val verifySkipTotal = (effectiveStart - requestStart).coerceAtLeast(0L)

                var call: Call? = null
                var watch: ActiveCallWatch? = null
                var watchdogSupervisor: Job? = null

                val attemptResult: AttemptResult = try {
                    val reqBuilder = Request.Builder()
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
                            if (consecutiveTransientErrors > 0 || consecutiveStalls > 0 || useAligned) {
                                header("Connection", "close")
                            }
                        }
                        .header("Accept-Encoding", "identity")
                        .tag(AllowHttpTag::class.java, AllowHttpTag(config.allowInsecureHttp))
                    if (effectiveStart > 0L) {
                        reqBuilder.header("Range", "bytes=$requestStart-")
                        config.validator?.let { reqBuilder.header("If-Range", it) }
                    }

                    val createdCall = effectiveClient.newCall(reqBuilder.build())
                    call = createdCall
                    activeCalls.register(config.downloadId, createdCall)
                    if (!shouldContinue()) {
                        createdCall.cancel()
                        return TransferOutcome.Paused
                    }

                    val activeWatch = ActiveCallWatch(0L, createdCall, 0)
                    watch = activeWatch
                    val connectTimeoutMs = if (config.isVpnActive) {
                        ActiveCallWatch.VPN_CONNECT_TIMEOUT_MS
                    } else {
                        ActiveCallWatch.STALL_CONNECT_TIMEOUT_MS
                    }
                    val readTimeoutMs = if (config.isVpnActive) {
                        ActiveCallWatch.VPN_READ_TIMEOUT_MS
                    } else {
                        ActiveCallWatch.STALL_READ_TIMEOUT_MS
                    }
                    val lowSpeedWindowMs = if (config.isVpnActive) {
                        ActiveCallWatch.VPN_LOW_SPEED_WINDOW_MS
                    } else {
                        ActiveCallWatch.LOW_SPEED_WINDOW_MS
                    }

                    val wdSupervisor = SupervisorJob(coroutineContext[Job])
                    watchdogSupervisor = wdSupervisor
                    CoroutineScope(wdSupervisor + Dispatchers.IO).launch {
                        while (isActive && shouldContinue()) {
                            delay(WATCHDOG_TICK_MS)
                            if (!shouldContinue()) break
                            val canCancelSafely = config.supportsRange || writtenAtomic.get() == 0L
                            if (!canCancelSafely) continue
                            val now = SystemClock.elapsedRealtime()
                            val since = activeWatch.waitingSinceElapsedMs.get()
                            val zeroByteStalled = since > 0L && (now - since) >= activeWatch.timeoutMs
                            val lowSpeedStalled = !isRateLimited() && activeWatch.checkLowSpeedStall(
                                nowElapsedMs = now,
                                thresholdBps = ActiveCallWatch.HARD_FLOOR_LOW_SPEED_BPS,
                                requiredDurationMs = lowSpeedWindowMs
                            )
                            if (zeroByteStalled || lowSpeedStalled) {
                                if (activeWatch.stalled.compareAndSet(false, true)) {
                                    runCatching { createdCall.cancel() }
                                }
                                break
                            }
                        }
                    }

                    activeWatch.beginNetworkWait(connectTimeoutMs)
                    val response = try {
                        createdCall.execute()
                    } finally {
                        activeWatch.endNetworkWait()
                    }

                    response.use { resp ->
                        if (!shouldContinue()) return@use AttemptResult.Final(TransferOutcome.Paused)
                        if (resp.code == 416 && effectiveStart > 0L) {
                            val totalFromRange = resp.header("Content-Range")
                                ?.substringAfterLast('/', "")
                                ?.trim()
                                ?.toLongOrNull()
                            return@use if (totalFromRange != null && totalFromRange == effectiveStart) {
                                AttemptResult.Final(TransferOutcome.Completed)
                            } else {
                                AttemptResult.Final(TransferOutcome.Restarted)
                            }
                        }
                        if (!resp.isSuccessful && resp.code != 206) {
                            val err = CapabilityProber.mapHttpFailure(resp.code)
                            return@use if (err.errorClass == ErrorClass.TRANSIENT) {
                                AttemptResult.Retryable(err)
                            } else {
                                AttemptResult.Final(TransferOutcome.Failed(err))
                            }
                        }
                        if (effectiveStart > 0L && resp.code == 200) {
                            return@use AttemptResult.Final(TransferOutcome.Restarted)
                        }
                        val body = resp.body ?: return@use AttemptResult.Retryable(
                            AppError(ErrorClass.TRANSIENT, "empty_body", "Server returned empty response.")
                        )
                        val expectedSegmentLen = body.contentLength()
                        var expectedStreamLen = expectedSegmentLen
                        var hasMoreSlices = false

                        if (resp.code == 206) {
                            val contentEncoding = resp.header("Content-Encoding")?.trim()
                            if (!contentEncoding.isNullOrEmpty() && !contentEncoding.equals("identity", ignoreCase = true)) {
                                return@use AttemptResult.Final(TransferOutcome.Restarted)
                            }
                            if (!validatorsMatch(resp, config)) {
                                return@use AttemptResult.Final(TransferOutcome.Restarted)
                            }
                            val contentRange = resp.header("Content-Range")?.trim()
                            val spec = contentRange?.takeIf { it.startsWith("bytes", ignoreCase = true) }
                                ?.substring(5)
                                ?.trim()
                            val rangePart = spec?.substringBefore('/')
                            val totalPart = spec?.substringAfter('/', "")
                            val echoStart = rangePart?.substringBefore('-')?.trim()?.toLongOrNull()
                            val echoEnd = rangePart?.substringAfter('-', "")?.trim()?.toLongOrNull()
                            val echoTotal = totalPart?.trim()?.takeIf { it.isNotEmpty() && it != "*" }?.toLongOrNull()
                            if (echoStart == null || echoStart != requestStart) {
                                return@use AttemptResult.Final(TransferOutcome.Restarted)
                            }
                            if (echoTotal != null && echoTotal < effectiveStart) {
                                return@use AttemptResult.Final(TransferOutcome.Restarted)
                            }
                            if (echoEnd != null) {
                                if (echoEnd < echoStart ||
                                    (effectiveStart > 0L && echoEnd < effectiveStart - 1L) ||
                                    (echoTotal != null && echoEnd >= echoTotal)
                                ) {
                                    return@use AttemptResult.Final(TransferOutcome.Restarted)
                                }
                                val rangeLen = echoEnd - echoStart + 1L
                                if (expectedSegmentLen >= 0L && expectedSegmentLen != rangeLen) {
                                    return@use AttemptResult.Final(TransferOutcome.Restarted)
                                }
                                if (expectedStreamLen < 0L) {
                                    expectedStreamLen = rangeLen
                                }
                                if (echoTotal != null && echoEnd < echoTotal - 1L) {
                                    hasMoreSlices = true
                                }
                            }
                        }

                        var streamBytesReceived = 0L
                        var buffered = 0
                        var lastFlushMs = SystemClock.elapsedRealtime()

                        suspend fun flushPending(force: Boolean = false): Boolean {
                            if (buffered <= 0) return true
                            val count = buffered
                            buffered = 0
                            lastFlushMs = SystemClock.elapsedRealtime()
                            if (rafMutex != null) {
                                var wrote = false
                                rafMutex.withLock {
                                    if (raf.channel.isOpen && (force || shouldContinue())) {
                                        writeBufferToRaf(raf, buffer, count)
                                        wrote = true
                                    }
                                }
                                if (!wrote) return false
                            } else {
                                if (!raf.channel.isOpen) return false
                                writeBufferToRaf(raf, buffer, count)
                            }
                            written += count
                            writtenAtomic.set(written)
                            onBytes(written)
                            return true
                        }

                        activeWatch.beginStreaming()
                        val streamEarlyResult: AttemptResult? = body.byteStream().use { input ->
                            if (verifySkipTotal > 0L) {
                                val verifyDiskBuf = ByteArray(OVERLAP_VERIFY_CHUNK_BYTES)
                                var verifiedOffset = 0L
                                while (verifiedOffset < verifySkipTotal) {
                                    coroutineContext.ensureActive()
                                    if (!shouldContinue()) {
                                        return@use AttemptResult.Final(TransferOutcome.Paused)
                                    }
                                    val want = minOf(buffer.size.toLong(), verifySkipTotal - verifiedOffset).toInt()
                                    activeWatch.beginNetworkWait(readTimeoutMs)
                                    val read = try {
                                        input.read(buffer, 0, want)
                                    } finally {
                                        activeWatch.endNetworkWait()
                                    }
                                    if (read == -1) {
                                        return@use AttemptResult.Retryable(
                                            AppError(
                                                ErrorClass.TRANSIENT,
                                                "stream_truncated",
                                                "Connection closed during overlap verification."
                                            )
                                        )
                                    }
                                    if (!shouldContinue() || !coroutineContext.isActive) {
                                        return@use AttemptResult.Final(TransferOutcome.Paused)
                                    }
                                    if (activeWatch.stalled.get()) {
                                        return@use AttemptResult.Retryable(
                                            AppError(ErrorClass.TRANSIENT, "transfer_stalled", "Connection stalled."),
                                            wasStall = true
                                        )
                                    }
                                    activeWatch.recordStreamBytes(read)
                                    acquireRate(read)
                                    if (!shouldContinue() || !coroutineContext.isActive) {
                                        return@use AttemptResult.Final(TransferOutcome.Paused)
                                    }

                                    var checkedInRead = 0
                                    while (checkedInRead < read) {
                                        val chunkLen = minOf(verifyDiskBuf.size, read - checkedInRead)
                                        val diskPos = requestStart + verifiedOffset + checkedInRead
                                        val readOk = if (rafMutex != null) {
                                            rafMutex.withLock {
                                                if (!raf.channel.isOpen) {
                                                    return@use AttemptResult.Final(TransferOutcome.Paused)
                                                }
                                                readExactAt(raf, diskPos, verifyDiskBuf, chunkLen)
                                            }
                                        } else {
                                            if (!raf.channel.isOpen) {
                                                return@use AttemptResult.Final(TransferOutcome.Paused)
                                            }
                                            readExactAt(raf, diskPos, verifyDiskBuf, chunkLen)
                                        }
                                        if (!readOk) {
                                            runCatching { createdCall.cancel() }
                                            return@use AttemptResult.Final(TransferOutcome.Restarted)
                                        }
                                        for (i in 0 until chunkLen) {
                                            if (buffer[checkedInRead + i] != verifyDiskBuf[i]) {
                                                runCatching { createdCall.cancel() }
                                                return@use AttemptResult.OverlapMismatch(alignedAttempted = useAligned)
                                            }
                                        }
                                        checkedInRead += chunkLen
                                    }
                                    verifiedOffset += read
                                    streamBytesReceived += read
                                }
                            }

                            val prepared = if (rafMutex != null) {
                                rafMutex.withLock {
                                    if (!shouldContinue() || !raf.channel.isOpen) {
                                        false
                                    } else {
                                        prepareFileOffset(raf, effectiveStart)
                                        true
                                    }
                                }
                            } else {
                                if (!raf.channel.isOpen) {
                                    false
                                } else {
                                    prepareFileOffset(raf, effectiveStart)
                                    true
                                }
                            }
                            if (!prepared) {
                                return@use AttemptResult.Final(TransferOutcome.Paused)
                            }

                            written = effectiveStart
                            writtenAtomic.set(written)

                            while (true) {
                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    if (buffered > 0) {
                                        withContext(NonCancellable) { runCatching { flushPending(force = true) } }
                                    }
                                    return@use AttemptResult.Final(TransferOutcome.Paused)
                                }
                                activeWatch.beginNetworkWait(readTimeoutMs)
                                val read = try {
                                    input.read(buffer, buffered, buffer.size - buffered)
                                } catch (io: IOException) {
                                    if (buffered > 0) {
                                        try {
                                            withContext(NonCancellable) { flushPending(force = true) }
                                        } catch (storageErr: StagingIoException) {
                                            throw storageErr
                                        } catch (_: Throwable) {
                                            // Preserve original network IOException
                                        }
                                    }
                                    throw io
                                } finally {
                                    activeWatch.endNetworkWait()
                                }
                                if (read == -1) {
                                    if (!flushPending(force = true)) {
                                        return@use AttemptResult.Final(TransferOutcome.Paused)
                                    }
                                    break
                                }
                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    if (buffered > 0) {
                                        withContext(NonCancellable) { runCatching { flushPending(force = true) } }
                                    }
                                    return@use AttemptResult.Final(TransferOutcome.Paused)
                                }
                                if (activeWatch.stalled.get()) {
                                    if (buffered > 0) {
                                        withContext(NonCancellable) { flushPending(force = true) }
                                    }
                                    return@use AttemptResult.Retryable(
                                        AppError(ErrorClass.TRANSIENT, "transfer_stalled", "Connection stalled."),
                                        wasStall = true
                                    )
                                }
                                activeWatch.recordStreamBytes(read)
                                acquireRate(read)
                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    if (buffered > 0) {
                                        withContext(NonCancellable) { runCatching { flushPending(force = true) } }
                                    }
                                    return@use AttemptResult.Final(TransferOutcome.Paused)
                                }
                                buffered += read
                                streamBytesReceived += read
                                val now = SystemClock.elapsedRealtime()
                                if (buffered >= buffer.size || (now - lastFlushMs) >= FLUSH_INTERVAL_MS) {
                                    if (!flushPending(force = false)) {
                                        return@use AttemptResult.Final(TransferOutcome.Paused)
                                    }
                                }
                            }
                            null
                        }
                        if (streamEarlyResult != null) return@use streamEarlyResult
                        when {
                            !shouldContinue() -> AttemptResult.Final(TransferOutcome.Paused)
                            activeWatch.stalled.get() -> AttemptResult.Retryable(
                                AppError(ErrorClass.TRANSIENT, "transfer_stalled", "Connection stalled."),
                                wasStall = true
                            )
                            expectedStreamLen >= 0L && streamBytesReceived < expectedStreamLen -> AttemptResult.Retryable(
                                AppError(ErrorClass.TRANSIENT, "stream_truncated", "Connection closed before download finished.")
                            )
                            hasMoreSlices -> {
                                if (config.supportsRange && written > attemptStart) {
                                    AttemptResult.ContinueSlice
                                } else {
                                    AttemptResult.Retryable(
                                        AppError(ErrorClass.TRANSIENT, "stream_truncated", "Connection closed before download finished.")
                                    )
                                }
                            }
                            else -> AttemptResult.Final(TransferOutcome.Completed)
                        }
                    }
                } catch (e: CancellationException) {
                    if (!shouldContinue()) AttemptResult.Final(TransferOutcome.Paused) else throw e
                } catch (e: CleartextPolicyException) {
                    AttemptResult.Final(
                        TransferOutcome.Failed(
                            AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked")
                        )
                    )
                } catch (e: StagingIoException) {
                    AttemptResult.Final(
                        TransferOutcome.Failed(
                            AppError(
                                ErrorClass.STORAGE,
                                if (e.isNoSpace) "no_space" else "storage_io",
                                if (e.isNoSpace) "Not enough free space to write the download." else "Could not write downloaded data to storage."
                            )
                        )
                    )
                } catch (e: Exception) {
                    when {
                        !shouldContinue() || !coroutineContext.isActive -> AttemptResult.Final(TransferOutcome.Paused)
                        watch?.stalled?.get() == true -> AttemptResult.Retryable(
                            AppError(ErrorClass.TRANSIENT, "transfer_stalled", "Connection stalled."),
                            wasStall = true
                        )
                        call?.isCanceled() == true -> AttemptResult.Final(TransferOutcome.Paused)
                        else -> AttemptResult.Retryable(
                            AppError(ErrorClass.TRANSIENT, "transfer_io", "Connection interrupted.")
                        )
                    }
                } finally {
                    watch?.endNetworkWait()
                    watchdogSupervisor?.cancel()
                    call?.let { activeCalls.unregister(config.downloadId, it) }
                }

                when (attemptResult) {
                    is AttemptResult.Final -> return attemptResult.outcome
                    AttemptResult.ContinueSlice -> {
                        if (!shouldContinue()) return TransferOutcome.Paused
                        if (useAligned && alignNextResume) {
                            preferAlignedResume = true
                        }
                        alignNextResume = false
                        consecutiveTransientErrors = 0
                        consecutiveStalls = 0
                        continue
                    }
                    is AttemptResult.OverlapMismatch -> {
                        if (!shouldContinue()) return TransferOutcome.Paused
                        if (!attemptResult.alignedAttempted && alignedCandidate != null) {
                            alignNextResume = true
                            runCatching { Uri.parse(config.url).host }.getOrNull()?.let { CachingDns.evict(it) }
                            delay(250L)
                            continue
                        }
                        return TransferOutcome.Restarted
                    }
                    is AttemptResult.Retryable -> {
                        if (!shouldContinue()) return TransferOutcome.Paused
                        val canResumeInline = config.supportsRange || written == 0L
                        if (!canResumeInline) return TransferOutcome.Failed(attemptResult.error)

                        if (written > attemptStart) {
                            if (useAligned && alignNextResume) {
                                preferAlignedResume = true
                            }
                            alignNextResume = false
                            consecutiveTransientErrors = 0
                            consecutiveStalls = 0
                        } else if (attemptResult.wasStall) {
                            consecutiveStalls++
                            if (consecutiveStalls > MAX_INLINE_RETRIES) {
                                return TransferOutcome.Failed(attemptResult.error)
                            }
                        } else {
                            consecutiveTransientErrors++
                            if (consecutiveTransientErrors > MAX_INLINE_RETRIES) {
                                return TransferOutcome.Failed(attemptResult.error)
                            }
                        }
                        runCatching { Uri.parse(config.url).host }.getOrNull()?.let { CachingDns.evict(it) }
                        val step = maxOf(consecutiveTransientErrors, consecutiveStalls).coerceAtLeast(1)
                        val backoffMs = (1_000L * step).coerceAtMost(8_000L)
                        delay(backoffMs)
                    }
                }
            }
            TransferOutcome.Paused
        } finally {
            withContext(NonCancellable) {
                budget.releaseAll(config.downloadId)
            }
        }
    }

    private fun validatorsMatch(response: Response, config: Config): Boolean {
        val fallbackValidator = config.validator?.trim()?.takeIf { it.isNotEmpty() }
        val fallbackLooksLikeETag = fallbackValidator != null &&
                (fallbackValidator.startsWith("\"") || fallbackValidator.startsWith("W/\"", ignoreCase = true))

        val expectedETag = config.expectedETag?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (fallbackLooksLikeETag) fallbackValidator else null
        val respETag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
        val bothStrongETags = expectedETag != null && respETag != null &&
                !expectedETag.startsWith("W/", ignoreCase = true) &&
                !respETag.startsWith("W/", ignoreCase = true)
        if (bothStrongETags) {
            return respETag == expectedETag
        }

        val expectedLastMod = config.expectedLastModified?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (!fallbackLooksLikeETag) fallbackValidator else null
        val respLastMod = response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedLastMod != null && respLastMod != null && respLastMod != expectedLastMod) {
            return false
        }
        return true
    }

    private fun prepareFileOffset(raf: RandomAccessFile, offset: Long) {
        try {
            if (raf.length() > offset) {
                raf.setLength(offset)
            }
            raf.seek(offset)
        } catch (e: IOException) {
            throw StagingIoException(isNoSpaceError(e), e)
        }
    }

    private fun writeBufferToRaf(raf: RandomAccessFile, data: ByteArray, length: Int) {
        try {
            raf.write(data, 0, length)
        } catch (e: IOException) {
            throw StagingIoException(isNoSpaceError(e), e)
        }
    }

    private fun readExactAt(raf: RandomAccessFile, offset: Long, dest: ByteArray, length: Int): Boolean {
        return try {
            if (offset < 0L || raf.length() < offset + length) return false
            raf.seek(offset)
            var pos = 0
            while (pos < length) {
                val n = raf.read(dest, pos, length - pos)
                if (n <= 0) return false
                pos += n
            }
            true
        } catch (e: IOException) {
            throw StagingIoException(isNoSpaceError(e), e)
        }
    }

    private companion object {
        const val WRITE_BUFFER_BYTES = 1024 * 1024
        const val OVERLAP_VERIFY_BYTES = 4096
        const val OVERLAP_VERIFY_CHUNK_BYTES = 64 * 1024
        const val FLUSH_INTERVAL_MS = 1_000L
        const val WATCHDOG_TICK_MS = 1_000L
        const val MAX_INLINE_RETRIES = 6
    }
}

@Singleton
class TsToMp4Remuxer @Inject constructor() {
    data class Result(val extension: String, val mimeType: String, val category: FileCategory)

    private val mutex = Mutex()

    /** Container remux only; serializes work, checks cancellation between samples, and syncs output. */
    suspend fun remux(input: File, output: File, shouldContinue: () -> Boolean = { true }): Result? = mutex.withLock {
        if (!input.isFile || input.length() < 188L) return@withLock null
        runCatching { output.delete() }
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            extractor.setDataSource(input.absolutePath)
            val tracks = (0 until extractor.trackCount).mapNotNull { index ->
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/") || mime.startsWith("video/")) Triple(index, format, mime) else null
            }
            if (tracks.isEmpty()) return@withLock null

            var initialBufferBytes = INITIAL_REMUX_BUFFER_BYTES
            tracks.forEach { (_, format, _) ->
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    val hint = runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
                    if (hint > initialBufferBytes) {
                        initialBufferBytes = hint.coerceAtMost(MAX_REMUX_BUFFER_BYTES)
                    }
                }
            }
            var buffer = ByteBuffer.allocateDirect(initialBufferBytes)
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = mutableMapOf<Int, Int>()
            var hasVideo = false
            var orientation = 0
            tracks.forEach { (index, format, mime) ->
                trackMap[index] = muxer.addTrack(format)
                if (mime.startsWith("video/")) {
                    hasVideo = true
                    if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                        orientation = runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
                    }
                }
            }
            if (orientation in setOf(90, 180, 270)) muxer.setOrientationHint(orientation)
            muxer.start()
            started = true
            tracks.forEach { (index, _, _) -> extractor.selectTrack(index) }
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (!shouldContinue()) throw CancellationException("Remux stopped")
                val knownSampleSize = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    extractor.sampleSize
                } else {
                    -1L
                }
                if (knownSampleSize > buffer.capacity()) {
                    if (knownSampleSize > MAX_REMUX_BUFFER_BYTES) {
                        throw IllegalStateException("MPEG-TS sample exceeds max remux buffer")
                    }
                    val nextCap = maxOf(knownSampleSize.toInt(), minOf(buffer.capacity() * 2, MAX_REMUX_BUFFER_BYTES))
                    buffer = EMPTY_DIRECT_BUFFER
                    buffer = ByteBuffer.allocateDirect(nextCap)
                }
                var size: Int
                while (true) {
                    buffer.clear()
                    size = try {
                        extractor.readSampleData(buffer, 0)
                    } catch (tooSmall: IllegalArgumentException) {
                        val currentCap = buffer.capacity()
                        if (currentCap >= MAX_REMUX_BUFFER_BYTES ||
                            !isLikelyBufferTooSmall(tooSmall, knownSampleSize, currentCap)
                        ) {
                            throw tooSmall
                        }
                        val grown = minOf(currentCap * 2, MAX_REMUX_BUFFER_BYTES)
                        buffer = EMPTY_DIRECT_BUFFER
                        buffer = ByteBuffer.allocateDirect(grown)
                        continue
                    }
                    break
                }
                if (size < 0) break
                if (size > buffer.capacity()) throw IllegalStateException("MPEG-TS sample exceeds remux buffer")
                trackMap[extractor.sampleTrackIndex]?.let { track ->
                    val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    info.set(0, size, extractor.sampleTime.coerceAtLeast(0L), flags)
                    muxer.writeSampleData(track, buffer, info)
                }
                if (!extractor.advance()) break
            }
            muxer.stop()
            started = false
            muxer.release()
            muxer = null
            FileOutputStream(output, true).use { it.fd.sync() }
            if (!output.isFile || output.length() <= 0L) {
                output.delete()
                null
            } else if (hasVideo) {
                Result("mp4", "video/mp4", FileCategory.VIDEO)
            } else {
                Result("m4a", "audio/mp4", FileCategory.AUDIO)
            }
        } catch (cancelled: CancellationException) {
            runCatching { output.delete() }
            throw cancelled
        } catch (_: OutOfMemoryError) {
            runCatching { output.delete() }
            null
        } catch (_: Exception) {
            runCatching { output.delete() }
            null
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun isLikelyBufferTooSmall(
        error: IllegalArgumentException,
        knownSampleSize: Long,
        capacity: Int
    ): Boolean {
        if (knownSampleSize in 0L..capacity.toLong()) return false
        val msg = error.message?.trim()
        if (msg.isNullOrEmpty()) return knownSampleSize < 0L
        return msg.contains("buffer", ignoreCase = true) ||
                msg.contains("size", ignoreCase = true) ||
                msg.contains("small", ignoreCase = true) ||
                msg.contains("capacity", ignoreCase = true) ||
                msg.contains("space", ignoreCase = true) ||
                msg.contains("length", ignoreCase = true)
    }

    private companion object {
        const val INITIAL_REMUX_BUFFER_BYTES = 3 * 1024 * 1024
        const val MAX_REMUX_BUFFER_BYTES = 16 * 1024 * 1024
        val EMPTY_DIRECT_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0)
    }
}