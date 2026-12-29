package com.udm.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.SystemClock
import com.udm.common.*
import com.udm.network.AllowHttpTag
import com.udm.network.CachingDns
import com.udm.network.CapabilityProber
import com.udm.network.CleartextPolicyException
import com.udm.network.SegmentedHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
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
        val extraHeaders: Map<String, String>
    )
    suspend fun runSuspend(
        config: Config,
        raf: RandomAccessFile,
        startBytes: Long,
        acquireRate: suspend (Int) -> Unit,
        shouldContinue: () -> Boolean,
        onBytes: (Long) -> Unit,
        rafMutex: Mutex? = null,
        clientOverride: OkHttpClient? = null
    ): TransferOutcome {
        if (!shouldContinue()) return TransferOutcome.Paused

        val effectiveClient = clientOverride ?: client
        budget.acquireBase(config.downloadId)
        val buffer = ByteArray(WRITE_BUFFER_BYTES)
        var written = if (config.supportsRange && startBytes > 0L) startBytes else 0L
        var consecutiveTransientErrors = 0

        return try {
            while (shouldContinue() && coroutineContext.isActive) {
                val attemptStart = written
                var call: Call? = null
                val attemptOutcome: TransferOutcome = try {
                    val reqBuilder = Request.Builder()
                        .url(config.url)
                        .header("Accept-Encoding", "identity")
                        .apply { if (consecutiveTransientErrors > 0) header("Connection", "close") }
                        .tag(AllowHttpTag::class.java, AllowHttpTag(config.allowInsecureHttp))
                    config.extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
                    val effectiveStart = if (config.supportsRange && written > 0L) written else 0L
                    if (effectiveStart > 0L) {
                        reqBuilder.header("Range", "bytes=$effectiveStart-")
                        config.validator?.let { reqBuilder.header("If-Range", it) }
                    }

                    val createdCall = effectiveClient.newCall(reqBuilder.build())
                    call = createdCall
                    activeCalls.register(config.downloadId, createdCall)
                    if (!shouldContinue()) {
                        createdCall.cancel()
                        return TransferOutcome.Paused
                    }

                    createdCall.execute().use { resp ->
                        if (!shouldContinue()) return TransferOutcome.Paused
                        if (resp.code == 416 && effectiveStart > 0L) {
                            val totalFromRange = resp.header("Content-Range")
                                ?.substringAfterLast('/', "")
                                ?.trim()
                                ?.toLongOrNull()
                            return if (totalFromRange != null && totalFromRange == effectiveStart) {
                                TransferOutcome.Completed
                            } else {
                                TransferOutcome.Restarted
                            }
                        }
                        if (!resp.isSuccessful && resp.code != 206) {
                            return@use TransferOutcome.Failed(CapabilityProber.mapHttpFailure(resp.code))
                        }
                        if (effectiveStart > 0L && resp.code == 200) {
                            return TransferOutcome.Restarted
                        }
                        if (resp.code == 206) {
                            val contentRange = resp.header("Content-Range")?.trim()
                            val spec = contentRange?.takeIf { it.startsWith("bytes", ignoreCase = true) }
                                ?.substring(5)
                                ?.trim()
                            val echoStart = spec
                                ?.substringBefore('/')
                                ?.substringBefore('-')
                                ?.trim()
                                ?.toLongOrNull()
                            if (echoStart == null || echoStart != effectiveStart) {
                                return TransferOutcome.Restarted
                            }
                        }
                        val body = resp.body ?: return@use TransferOutcome.Failed(
                            AppError(ErrorClass.TRANSIENT, "empty_body", "Server returned empty response.")
                        )
                        val expectedSegmentLen = body.contentLength()

                        if (rafMutex != null) {
                            rafMutex.withLock {
                                if (!shouldContinue()) return TransferOutcome.Paused
                                prepareFileOffset(raf, effectiveStart)
                            }
                        } else {
                            prepareFileOffset(raf, effectiveStart)
                        }

                        written = effectiveStart
                        var buffered = 0
                        var lastFlushMs = SystemClock.elapsedRealtime()

                        suspend fun flushPending(): Boolean {
                            if (buffered <= 0) return true
                            val count = buffered
                            buffered = 0
                            lastFlushMs = SystemClock.elapsedRealtime()
                            if (rafMutex != null) {
                                var wrote = false
                                rafMutex.withLock {
                                    if (shouldContinue()) {
                                        raf.write(buffer, 0, count)
                                        wrote = true
                                    }
                                }
                                if (!wrote) return false
                            } else {
                                raf.write(buffer, 0, count)
                            }
                            written += count
                            onBytes(written)
                            return true
                        }

                        body.byteStream().use { input ->
                            while (true) {
                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    if (buffered > 0) runCatching { flushPending() }
                                    return TransferOutcome.Paused
                                }
                                val read = try {
                                    input.read(buffer, buffered, buffer.size - buffered)
                                } catch (io: IOException) {
                                    if (buffered > 0) runCatching { flushPending() }
                                    throw io
                                }
                                if (read == -1) {
                                    if (!flushPending()) return TransferOutcome.Paused
                                    break
                                }
                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    if (buffered > 0) runCatching { flushPending() }
                                    return TransferOutcome.Paused
                                }
                                acquireRate(read)
                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    if (buffered > 0) runCatching { flushPending() }
                                    return TransferOutcome.Paused
                                }
                                buffered += read
                                val now = SystemClock.elapsedRealtime()
                                if (buffered >= buffer.size || (now - lastFlushMs) >= FLUSH_INTERVAL_MS) {
                                    if (!flushPending()) return TransferOutcome.Paused
                                }
                            }
                        }
                        if (!shouldContinue()) {
                            TransferOutcome.Paused
                        } else if (expectedSegmentLen >= 0L && (written - effectiveStart) < expectedSegmentLen) {
                            TransferOutcome.Failed(
                                AppError(ErrorClass.TRANSIENT, "stream_truncated", "Connection closed before download finished.")
                            )
                        } else {
                            TransferOutcome.Completed
                        }
                    }
                } catch (e: CancellationException) {
                    if (!shouldContinue()) TransferOutcome.Paused else throw e
                } catch (e: CleartextPolicyException) {
                    TransferOutcome.Failed(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
                } catch (e: Exception) {
                    if (!shouldContinue() || !coroutineContext.isActive || call?.isCanceled() == true) {
                        TransferOutcome.Paused
                    } else {
                        TransferOutcome.Failed(AppError(ErrorClass.TRANSIENT, "transfer_io", "Connection interrupted."))
                    }
                } finally {
                    call?.let { activeCalls.unregister(config.downloadId, it) }
                }

                if (attemptOutcome !is TransferOutcome.Failed ||
                    attemptOutcome.error.errorClass != ErrorClass.TRANSIENT ||
                    !shouldContinue()
                ) {
                    return attemptOutcome
                }

                val canResumeInline = config.supportsRange || written == 0L
                if (!canResumeInline) return attemptOutcome

                if (written > attemptStart) {
                    consecutiveTransientErrors = 0
                } else {
                    consecutiveTransientErrors++
                }
                if (consecutiveTransientErrors > MAX_INLINE_RETRIES) {
                    return attemptOutcome
                }
                runCatching { Uri.parse(config.url).host }.getOrNull()?.let { CachingDns.evict(it) }
                val backoffMs = (1_000L * consecutiveTransientErrors).coerceAtMost(8_000L)
                delay(backoffMs)
            }
            TransferOutcome.Paused
        } finally {
            withContext(NonCancellable) {
                budget.releaseAll(config.downloadId)
            }
        }
    }

    private fun prepareFileOffset(raf: RandomAccessFile, offset: Long) {
        if (raf.length() > offset) {
            runCatching { raf.setLength(offset) }
        }
        raf.seek(offset)
    }

    private companion object {
        const val WRITE_BUFFER_BYTES = 1024 * 1024
        const val FLUSH_INTERVAL_MS = 1_000L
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
            val buffer = ByteBuffer.allocateDirect(3 * 1024 * 1024)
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
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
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
        } catch (_: Exception) {
            runCatching { output.delete() }
            null
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }
}