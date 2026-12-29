package com.udm.download

import android.os.SystemClock
import com.udm.common.AppError
import com.udm.common.ErrorClass
import com.udm.common.FileCategory
import com.udm.common.RedactingLogger
import com.udm.network.AllowHttpTag
import com.udm.network.CapabilityProber
import com.udm.network.CleartextPolicyException
import com.udm.storage.FileNameSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

data class HlsVariant(
    val url: String,
    val bandwidth: Long,
    val width: Int?,
    val height: Int?,
    val codecs: String?,
    val averageBandwidth: Long? = null
) {
    val effectiveBandwidth: Long
        get() = averageBandwidth?.takeIf { it > 0L } ?: bandwidth

    val qualityLabel: String
        get() = when {
            height != null && height > 0 -> "${height}p"
            effectiveBandwidth > 0L -> "${(effectiveBandwidth / 1000L)} kbps"
            else -> "HLS"
        }
}

data class HlsSegment(
    val index: Int,
    val url: String,
    val durationSec: Double,
    val byteRangeStart: Long? = null,
    val byteRangeLength: Long? = null,
    val encryptionMethod: String = "NONE",
    val keyUri: String? = null,
    val keyIvHex: String? = null,
    val mediaSequence: Long = 0L
)

sealed interface HlsPlaylist {
    data class Master(val variants: List<HlsVariant>) : HlsPlaylist
    data class Media(
        val segments: List<HlsSegment>,
        val initMapUrl: String?,
        val initMapByteRangeStart: Long? = null,
        val initMapByteRangeLength: Long? = null,
        val isLive: Boolean
    ) : HlsPlaylist
}

object HlsPlaylistParser {
    private val HLS_MIME_HINTS = setOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl"
    )

    fun isHlsUrl(rawUrl: String?, mimeType: String? = null): Boolean {
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        if (mime in HLS_MIME_HINTS) return true
        val url = rawUrl?.trim().orEmpty()
        if (url.isBlank()) return false
        val path = (url.toHttpUrlOrNull()?.encodedPath
            ?: url.substringBefore('?').substringBefore('#'))
            .lowercase(Locale.US)
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return true
        val lower = url.lowercase(Locale.US)
        return lower.contains(".m3u8?") || lower.contains(".m3u8&") || lower.contains("format=m3u8")
    }

    fun parse(baseUrl: String, content: String): HlsPlaylist? {
        val lines = content.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.none { it.startsWith("#EXTM3U") }) return null

        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF:") }
        if (isMaster) {
            val variants = mutableListOf<HlsVariant>()
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val bw = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                    val avgBw = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()?.takeIf { it > 0L }
                    val res = attrs["RESOLUTION"]
                    val w = res?.substringBefore('x', "")?.toIntOrNull()
                    val h = res?.substringAfter('x', "")?.toIntOrNull()
                    val codecs = attrs["CODECS"]
                    var j = i + 1
                    while (j < lines.size && lines[j].startsWith('#')) j++
                    if (j < lines.size) {
                        val resolved = resolveUrl(baseUrl, lines[j])
                        if (resolved != null) {
                            variants.add(
                                HlsVariant(
                                    url = resolved,
                                    bandwidth = bw,
                                    width = w,
                                    height = h,
                                    codecs = codecs,
                                    averageBandwidth = avgBw
                                )
                            )
                        }
                        i = j
                    }
                }
                i++
            }
            val sorted = variants
                .distinctBy { it.url }
                .sortedWith(compareByDescending<HlsVariant> { it.height ?: 0 }.thenByDescending { it.bandwidth })
            return if (sorted.isNotEmpty()) HlsPlaylist.Master(sorted) else null
        }

        val segments = mutableListOf<HlsSegment>()
        var mediaSeq = 0L
        var hasEndList = false
        var initMapUrl: String? = null
        var initMapStart: Long? = null
        var initMapLen: Long? = null
        var currentEncMethod = "NONE"
        var currentKeyUri: String? = null
        var currentKeyIv: String? = null
        var pendingDuration = 0.0
        var pendingRangeLen: Long? = null
        var pendingRangeStart: Long? = null
        var lastRangeEnd = 0L

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-ENDLIST") -> {
                    hasEndList = true
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    attrs["URI"]?.let { uri -> initMapUrl = resolveUrl(baseUrl, uri) }
                    attrs["BYTERANGE"]?.let { br ->
                        val (len, start) = parseByteRange(br, 0L)
                        initMapLen = len
                        initMapStart = start
                    }
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    currentEncMethod = attrs["METHOD"]?.uppercase(Locale.US) ?: "NONE"
                    currentKeyUri = attrs["URI"]?.let { resolveUrl(baseUrl, it) }
                    currentKeyIv = attrs["IV"]
                }
                line.startsWith("#EXTINF:") -> {
                    pendingDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val (len, start) = parseByteRange(line.substringAfter(':').trim(), lastRangeEnd)
                    pendingRangeLen = len
                    pendingRangeStart = start
                    if (len != null && start != null) {
                        lastRangeEnd = start + len
                    }
                }
                !line.startsWith('#') -> {
                    val segUrl = resolveUrl(baseUrl, line)
                    if (segUrl != null) {
                        val idx = segments.size
                        segments.add(
                            HlsSegment(
                                index = idx,
                                url = segUrl,
                                durationSec = pendingDuration,
                                byteRangeStart = pendingRangeStart,
                                byteRangeLength = pendingRangeLen,
                                encryptionMethod = currentEncMethod,
                                keyUri = currentKeyUri,
                                keyIvHex = currentKeyIv,
                                mediaSequence = mediaSeq + idx
                            )
                        )
                    }
                    pendingDuration = 0.0
                    pendingRangeLen = null
                    pendingRangeStart = null
                }
            }
        }
        return if (segments.isNotEmpty()) {
            HlsPlaylist.Media(
                segments = segments,
                initMapUrl = initMapUrl,
                initMapByteRangeStart = initMapStart,
                initMapByteRangeLength = initMapLen,
                isLive = !hasEndList
            )
        } else {
            null
        }
    }

    fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String? {
        val clean = relativeOrAbsolute.trim().trim('"')
        if (clean.isEmpty()) return null
        val base = baseUrl.toHttpUrlOrNull() ?: return clean.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        }
        return base.resolve(clean)?.toString()
    }

    private fun parseByteRange(spec: String, defaultOffset: Long): Pair<Long?, Long?> {
        val clean = spec.trim().trim('"')
        val len = clean.substringBefore('@').toLongOrNull() ?: return null to null
        val start = if (clean.contains('@')) {
            clean.substringAfter('@').toLongOrNull() ?: defaultOffset
        } else {
            defaultOffset
        }
        return len to start
    }

    private fun parseAttributes(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val regex = Regex("""([A-Z0-9\-]+)=("([^"]*)"|[^,]*)""")
        regex.findAll(raw).forEach { m ->
            val key = m.groupValues[1].uppercase(Locale.US)
            val value = if (m.groupValues[2].startsWith('"')) m.groupValues[3] else m.groupValues[2]
            result[key] = value.trim()
        }
        return result
    }
}

@Singleton
class HlsTransfer @Inject constructor(
    private val client: OkHttpClient,
    private val activeCalls: ActiveTransferRegistry,
    private val budget: ConnectionBudget
) {
    companion object {
        private const val TAG = "HlsTransfer"
        private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
        private const val MAX_KEY_BYTES = 1024
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val SAMPLE_HEADER_BYTES = 8 * 1024
        private const val MAX_SEGMENT_RETRIES = 3
        private const val MAX_PARALLEL_SEGMENTS = 6
        private const val MAX_IN_FLIGHT_DISK_BYTES = 48L * 1024L * 1024L
        private const val STATE_FLUSH_SEGMENTS = 5
        private const val STATE_FLUSH_INTERVAL_MS = 2_000L
        private const val HLS_STALL_CONNECT_TIMEOUT_MS = 12_000L
        private const val HLS_STALL_READ_TIMEOUT_MS = 15_000L
        private const val WATCHDOG_TICK_MS = 1_000L
        private val watchIdSeq = AtomicLong(0L)
    }

    data class Config(
        val downloadId: Long,
        val url: String,
        val initialFileName: String,
        val allowInsecureHttp: Boolean,
        val extraHeaders: Map<String, String>
    )

    data class ResolvedMetadata(
        val fileName: String,
        val mimeType: String,
        val category: FileCategory,
        val finalMediaUrl: String
    )

    private data class ResumeState(
        val mediaPlaylistUrl: String,
        val nextSegmentIndex: Int,
        val bytesWritten: Long
    )

    fun stateFileFor(stagingFile: File): File =
        File(stagingFile.parentFile, "${stagingFile.nameWithoutExtension}.hls.state")

    fun tempDirFor(stagingFile: File): File =
        File(stagingFile.parentFile, "${stagingFile.nameWithoutExtension}.hls.tmp")

    fun cleanupState(stagingFile: File) {
        val state = stateFileFor(stagingFile)
        if (state.exists()) runCatching { state.delete() }
        val tmpDir = tempDirFor(stagingFile)
        if (tmpDir.exists()) runCatching { tmpDir.deleteRecursively() }
    }
    suspend fun run(
        config: Config,
        stagingFile: File,
        acquireRate: suspend (Int) -> Unit,
        shouldContinue: () -> Boolean,
        onMetadataResolved: suspend (ResolvedMetadata) -> Unit,
        onProgress: suspend (writtenBytes: Long, estimatedTotalBytes: Long?) -> Unit,
        onCompletedExactSize: suspend (finalBytes: Long) -> Unit,
        clientOverride: OkHttpClient? = null
    ): TransferOutcome {
        if (!shouldContinue()) return TransferOutcome.Paused

        val activeClient = clientOverride ?: client
        val tempDir = tempDirFor(stagingFile)
        budget.acquireBase(config.downloadId)

        return try {
            if (!shouldContinue()) return TransferOutcome.Paused

            // Clean any stale uncommitted temp segment files from an earlier pause/crash.
            if (tempDir.exists()) runCatching { tempDir.deleteRecursively() }
            if (!tempDir.mkdirs() && !tempDir.isDirectory) {
                return TransferOutcome.Failed(
                    AppError(ErrorClass.STORAGE, "hls_temp_dir", "Could not create HLS temp workspace.")
                )
            }
            val stateFile = stateFileFor(stagingFile)
            val savedState = readResumeState(stateFile)
            val playlistUrlToFetch = config.url

            val initialFetch = fetchText(
                downloadId = config.downloadId,
                url = playlistUrlToFetch,
                allowHttp = config.allowInsecureHttp,
                headers = config.extraHeaders,
                shouldContinue = shouldContinue,
                httpClient = activeClient
            )
            val (resolvedFirstUrl, firstText) = when (initialFetch) {
                is FetchResult.Ok -> initialFetch.finalUrl to initialFetch.text
                is FetchResult.Paused -> return TransferOutcome.Paused
                is FetchResult.Failed -> return TransferOutcome.Failed(initialFetch.error)
            }

            val parsedFirst = HlsPlaylistParser.parse(resolvedFirstUrl, firstText)
                ?: return TransferOutcome.Failed(
                    AppError(ErrorClass.PERMANENT, "hls_invalid_playlist", "Invalid or unsupported HLS playlist.")
                )

            val (mediaUrl, mediaPlaylist) = when (parsedFirst) {
                is HlsPlaylist.Media -> resolvedFirstUrl to parsedFirst
                is HlsPlaylist.Master -> {
                    val chosen = parsedFirst.variants.firstOrNull()
                        ?: return TransferOutcome.Failed(
                            AppError(ErrorClass.PERMANENT, "hls_no_variants", "No playable HLS stream variants found.")
                        )
                    val subFetch = fetchText(
                        downloadId = config.downloadId,
                        url = chosen.url,
                        allowHttp = config.allowInsecureHttp,
                        headers = config.extraHeaders,
                        shouldContinue = shouldContinue,
                        httpClient = activeClient
                    )
                    val (finalSubUrl, subText) = when (subFetch) {
                        is FetchResult.Ok -> subFetch.finalUrl to subFetch.text
                        is FetchResult.Paused -> return TransferOutcome.Paused
                        is FetchResult.Failed -> return TransferOutcome.Failed(subFetch.error)
                    }
                    val parsedMedia = HlsPlaylistParser.parse(finalSubUrl, subText) as? HlsPlaylist.Media
                        ?: return TransferOutcome.Failed(
                            AppError(ErrorClass.PERMANENT, "hls_invalid_variant", "Could not parse HLS variant playlist.")
                        )
                    finalSubUrl to parsedMedia
                }
            }

            if (mediaPlaylist.segments.isEmpty()) {
                return TransferOutcome.Failed(
                    AppError(ErrorClass.PERMANENT, "hls_empty_stream", "HLS playlist contains no media segments.")
                )
            }

            val unsupportedMethod = mediaPlaylist.segments
                .map { it.encryptionMethod }
                .firstOrNull { it != "NONE" && it != "AES-128" }
            if (unsupportedMethod != null) {
                return TransferOutcome.Failed(
                    AppError(
                        ErrorClass.POLICY,
                        "hls_drm_unsupported",
                        "DRM-encrypted stream ($unsupportedMethod) cannot be downloaded."
                    )
                )
            }

            var (outExt, outMime, outCategory) = detectContainer(mediaPlaylist, mediaUrl)
            var playableName = buildPlayableFileName(config.initialFileName, outExt)
            onMetadataResolved(
                ResolvedMetadata(
                    fileName = playableName,
                    mimeType = outMime,
                    category = outCategory,
                    finalMediaUrl = mediaUrl
                )
            )
            var startIndex = 0
            var writtenBytes = 0L
            if (savedState != null &&
                stagingFile.exists() &&
                stagingFile.length() >= savedState.bytesWritten &&
                savedState.nextSegmentIndex in 0..mediaPlaylist.segments.size
            ) {
                startIndex = savedState.nextSegmentIndex
                writtenBytes = savedState.bytesWritten
                if (savedState.mediaPlaylistUrl != mediaUrl) {
                    writeResumeState(stateFile, ResumeState(mediaUrl, startIndex, writtenBytes))
                }
            }
            val keyCache = ConcurrentHashMap<String, ByteArray>()
            val keyLocks = ConcurrentHashMap<String, Mutex>()
            val totalSegments = mediaPlaylist.segments.size

            val raf = RandomAccessFile(stagingFile, "rw")
            try {
                if (raf.length() > writtenBytes) {
                    runCatching { raf.setLength(writtenBytes) }
                }
                raf.seek(writtenBytes)
                onProgress(writtenBytes, null)
                if (startIndex == 0 && !mediaPlaylist.initMapUrl.isNullOrBlank()) {
                    val initFile = File(tempDir, "init.seg")
                    val initRes = fetchStreamToFileWithRetry(
                        downloadId = config.downloadId,
                        url = mediaPlaylist.initMapUrl,
                        allowHttp = config.allowInsecureHttp,
                        headers = config.extraHeaders,
                        byteRangeStart = mediaPlaylist.initMapByteRangeStart,
                        byteRangeLength = mediaPlaylist.initMapByteRangeLength,
                        targetFile = initFile,
                        aesKey = null,
                        aesIvHex = null,
                        mediaSequence = 0L,
                        shouldContinue = shouldContinue,
                        httpClient = activeClient
                    )
                    when (initRes) {
                        is FileResult.Paused -> return TransferOutcome.Paused
                        is FileResult.Failed -> return TransferOutcome.Failed(initRes.error)
                        is FileResult.Ok -> {
                            try {
                                if (!shouldContinue()) return TransferOutcome.Paused
                                val headerSample = readSampleHeader(initRes.file, SAMPLE_HEADER_BYTES)
                                if (isAudioOnlyMp4Init(headerSample)) {
                                    outExt = "m4a"
                                    outMime = "audio/mp4"
                                    outCategory = FileCategory.AUDIO
                                    playableName = buildPlayableFileName(config.initialFileName, outExt)
                                    onMetadataResolved(
                                        ResolvedMetadata(
                                            fileName = playableName,
                                            mimeType = outMime,
                                            category = outCategory,
                                            finalMediaUrl = mediaUrl
                                        )
                                    )
                                }
                                val wroteInit = appendFileWithRate(
                                    raf = raf,
                                    sourceFile = initRes.file,
                                    acquireRate = acquireRate,
                                    shouldContinue = shouldContinue
                                ) { delta ->
                                    writtenBytes += delta
                                    onProgress(writtenBytes, null)
                                }
                                if (!wroteInit || !shouldContinue()) return TransferOutcome.Paused
                            } finally {
                                runCatching { initRes.file.delete() }
                            }
                        }
                    }
                }

                val abortFlag = AtomicBoolean(false)
                val firstFailure = AtomicReference<AppError?>(null)
                val keepGoing: () -> Boolean = { shouldContinue() && !abortFlag.get() }
                val activeWatches = ConcurrentHashMap<Long, ActiveCallWatch>()
                val inFlightDiskBytes = AtomicLong(0L)
                val baseSlotInUse = AtomicBoolean(false)
                var lastFlushedCompletedCount = startIndex
                var latestCompletedCount = startIndex
                var lastStateFlushElapsedMs = SystemClock.elapsedRealtime()

                fun flushResumeStateIfDirty(force: Boolean) {
                    if (latestCompletedCount <= lastFlushedCompletedCount) return
                    val now = SystemClock.elapsedRealtime()
                    val segDelta = latestCompletedCount - lastFlushedCompletedCount
                    if (force || segDelta >= STATE_FLUSH_SEGMENTS || (now - lastStateFlushElapsedMs) >= STATE_FLUSH_INTERVAL_MS) {
                        writeResumeState(stateFile, ResumeState(mediaUrl, latestCompletedCount, writtenBytes))
                        lastFlushedCompletedCount = latestCompletedCount
                        lastStateFlushElapsedMs = now
                    }
                }

                val pipelineOutcome: TransferOutcome? = coroutineScope {
                    val inFlight = ArrayDeque<Pair<Int, Deferred<PreparedSegmentResult>>>()
                    var nextToDispatch = startIndex

                    val watchdogJob = launch {
                        while (isActive && keepGoing()) {
                            delay(WATCHDOG_TICK_MS)
                            if (!keepGoing()) break
                            val now = SystemClock.elapsedRealtime()
                            for (watch in activeWatches.values) {
                                val since = watch.waitingSinceElapsedMs.get()
                                if (since > 0L && (now - since) >= watch.timeoutMs) {
                                    if (watch.stalled.compareAndSet(false, true)) {
                                        RedactingLogger.w(
                                            TAG,
                                            "HLS stall watchdog cancelling segment ${watch.segmentIndex} after ${now - since}ms"
                                        )
                                        runCatching { watch.call.cancel() }
                                    }
                                }
                            }
                        }
                    }

                    suspend fun fillWindow() {
                        while (nextToDispatch < totalSegments && inFlight.size < MAX_PARALLEL_SEGMENTS && keepGoing()) {
                            // Anti-deadlock rule: always allow at least 1 segment even if disk buffer reached cap.
                            if (inFlight.isNotEmpty() && inFlightDiskBytes.get() >= MAX_IN_FLIGHT_DISK_BYTES) {
                                break
                            }
                            val usesExtraSlot = if (baseSlotInUse.compareAndSet(false, true)) {
                                false
                            } else if (budget.tryAcquireExtra(config.downloadId, MAX_PARALLEL_SEGMENTS)) {
                                true
                            } else {
                                break
                            }

                            val segIdx = nextToDispatch++
                            val seg = mediaPlaylist.segments[segIdx]
                            val segFile = File(tempDir, "seg_$segIdx.tmp")
                            val deferred = async {
                                try {
                                    val prepared = fetchAndPrepareSegmentToDisk(
                                        config = config,
                                        segment = seg,
                                        targetFile = segFile,
                                        keyCache = keyCache,
                                        keyLocks = keyLocks,
                                        shouldContinue = keepGoing,
                                        onWatchStart = { w -> activeWatches[w.id] = w },
                                        onWatchEnd = { w -> activeWatches.remove(w.id) },
                                        httpClient = activeClient
                                    )
                                    when (prepared) {
                                        is PreparedSegmentResult.Ok -> {
                                            inFlightDiskBytes.addAndGet(prepared.sizeBytes)
                                        }
                                        is PreparedSegmentResult.Failed -> {
                                            if (firstFailure.compareAndSet(null, prepared.error)) {
                                                abortFlag.set(true)
                                                activeCalls.cancelAll(config.downloadId)
                                            }
                                        }
                                        PreparedSegmentResult.Paused -> Unit
                                    }
                                    prepared
                                } finally {
                                    if (usesExtraSlot) {
                                        withContext(NonCancellable) {
                                            budget.release(config.downloadId, 1)
                                        }
                                    } else {
                                        baseSlotInUse.set(false)
                                    }
                                }
                            }
                            inFlight.addLast(segIdx to deferred)
                        }
                    }

                    try {
                        fillWindow()
                        while (inFlight.isNotEmpty()) {
                            if (!shouldContinue() || !coroutineContext.isActive) {
                                return@coroutineScope TransferOutcome.Paused
                            }
                            firstFailure.get()?.let { err ->
                                return@coroutineScope TransferOutcome.Failed(err)
                            }

                            val (idx, headDeferred) = inFlight.removeFirst()
                            val headResult = headDeferred.await()

                            if (headResult !is PreparedSegmentResult.Ok) {
                                return@coroutineScope when (headResult) {
                                    PreparedSegmentResult.Paused -> {
                                        val err = firstFailure.get()
                                        if (err != null) TransferOutcome.Failed(err) else TransferOutcome.Paused
                                    }
                                    is PreparedSegmentResult.Failed -> {
                                        TransferOutcome.Failed(firstFailure.get() ?: headResult.error)
                                    }
                                    is PreparedSegmentResult.Ok -> error("unreachable")
                                }
                            }

                            val headFile = headResult.file
                            val headSize = headResult.sizeBytes
                            val segContentType = headResult.contentType
                            try {
                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    return@coroutineScope TransferOutcome.Paused
                                }

                                // Keep parallel prefetch window saturated while streaming this segment to staging.
                                fillWindow()

                                // Refine container format from a tiny sample of segment 0 (no full-segment RAM load).
                                if (idx == 0 && mediaPlaylist.initMapUrl.isNullOrBlank()) {
                                    val sample = readSampleHeader(headFile, SAMPLE_HEADER_BYTES)
                                    val refined = detectContainerFromSample(sample, segContentType)
                                    if (refined != null && refined.first != outExt) {
                                        outExt = refined.first
                                        outMime = refined.second
                                        outCategory = refined.third
                                        playableName = buildPlayableFileName(config.initialFileName, outExt)
                                        onMetadataResolved(
                                            ResolvedMetadata(
                                                fileName = playableName,
                                                mimeType = outMime,
                                                category = outCategory,
                                                finalMediaUrl = mediaUrl
                                            )
                                        )
                                    }
                                }

                                if (!shouldContinue() || !coroutineContext.isActive) {
                                    return@coroutineScope TransferOutcome.Paused
                                }

                                val segStartOffset = writtenBytes
                                val completedWrite = appendFileWithRate(
                                    raf = raf,
                                    sourceFile = headFile,
                                    acquireRate = acquireRate,
                                    shouldContinue = shouldContinue
                                ) { delta ->
                                    writtenBytes += delta
                                    onProgress(writtenBytes, null)
                                }
                                if (!completedWrite) {
                                    runCatching {
                                        raf.setLength(segStartOffset)
                                        raf.seek(segStartOffset)
                                    }
                                    writtenBytes = segStartOffset
                                    return@coroutineScope TransferOutcome.Paused
                                }

                                latestCompletedCount = idx + 1
                                flushResumeStateIfDirty(force = false)

                                val estimatedTotal = if (latestCompletedCount < totalSegments) {
                                    ((writtenBytes.toDouble() * totalSegments.toDouble()) / latestCompletedCount.toDouble())
                                        .toLong()
                                        .coerceAtLeast(writtenBytes + 1L)
                                } else {
                                    writtenBytes
                                }
                                onProgress(writtenBytes, estimatedTotal)
                            } finally {
                                runCatching { headFile.delete() }
                                inFlightDiskBytes.addAndGet(-headSize)
                            }

                            fillWindow()
                        }

                        if (!shouldContinue() || !coroutineContext.isActive) {
                            TransferOutcome.Paused
                        } else {
                            firstFailure.get()?.let { TransferOutcome.Failed(it) }
                        }
                    } finally {
                        watchdogJob.cancel()
                        activeWatches.clear()
                        flushResumeStateIfDirty(force = true)
                        if (inFlight.isNotEmpty()) {
                            abortFlag.set(true)
                            activeCalls.cancelAll(config.downloadId)
                            while (inFlight.isNotEmpty()) {
                                inFlight.removeFirst().second.cancel()
                            }
                        }
                    }
                }

                if (pipelineOutcome != null) return pipelineOutcome

                raf.fd.sync()
                cleanupState(stagingFile)
                onCompletedExactSize(writtenBytes)
                TransferOutcome.Completed
            } finally {
                runCatching { raf.close() }
            }
        } catch (e: CancellationException) {
            if (!shouldContinue()) TransferOutcome.Paused else throw e
        } catch (e: CleartextPolicyException) {
            TransferOutcome.Failed(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
        } catch (e: Exception) {
            if (!shouldContinue() || !coroutineContext.isActive) {
                TransferOutcome.Paused
            } else {
                RedactingLogger.e(TAG, "HLS transfer error: ${e.javaClass.simpleName}")
                TransferOutcome.Failed(AppError(ErrorClass.TRANSIENT, "hls_io", "HLS stream download interrupted."))
            }
        } finally {
            runCatching { if (tempDir.exists()) tempDir.deleteRecursively() }
            withContext(NonCancellable) {
                budget.releaseAll(config.downloadId)
            }
        }
    }
    private suspend fun fetchAndPrepareSegmentToDisk(
        config: Config,
        segment: HlsSegment,
        targetFile: File,
        keyCache: ConcurrentHashMap<String, ByteArray>,
        keyLocks: ConcurrentHashMap<String, Mutex>,
        shouldContinue: () -> Boolean,
        onWatchStart: ((ActiveCallWatch) -> Unit)? = null,
        onWatchEnd: ((ActiveCallWatch) -> Unit)? = null,
        httpClient: OkHttpClient = client
    ): PreparedSegmentResult {
        if (!shouldContinue() || !coroutineContext.isActive) {
            return PreparedSegmentResult.Paused
        }

        val aesKey: ByteArray? = if (segment.encryptionMethod == "AES-128") {
            val keyUri = segment.keyUri ?: return PreparedSegmentResult.Failed(
                AppError(ErrorClass.PERMANENT, "hls_missing_key", "Encrypted HLS segment is missing its key URL.")
            )
            when (val keyRes = resolveAesKey(
                config = config,
                keyUri = keyUri,
                keyCache = keyCache,
                keyLocks = keyLocks,
                shouldContinue = shouldContinue,
                onWatchStart = onWatchStart,
                onWatchEnd = onWatchEnd,
                httpClient = httpClient
            )) {
                is BytesResult.Paused -> return PreparedSegmentResult.Paused
                is BytesResult.Failed -> return PreparedSegmentResult.Failed(keyRes.error)
                is BytesResult.Ok -> keyRes.bytes
            }
        } else {
            null
        }

        return when (val segRes = fetchStreamToFileWithRetry(
            downloadId = config.downloadId,
            url = segment.url,
            allowHttp = config.allowInsecureHttp,
            headers = config.extraHeaders,
            byteRangeStart = segment.byteRangeStart,
            byteRangeLength = segment.byteRangeLength,
            targetFile = targetFile,
            aesKey = aesKey,
            aesIvHex = segment.keyIvHex,
            mediaSequence = segment.mediaSequence,
            shouldContinue = shouldContinue,
            segmentIndex = segment.index,
            onWatchStart = onWatchStart,
            onWatchEnd = onWatchEnd,
            httpClient = httpClient
        )) {
            is FileResult.Paused -> PreparedSegmentResult.Paused
            is FileResult.Failed -> PreparedSegmentResult.Failed(segRes.error)
            is FileResult.Ok -> PreparedSegmentResult.Ok(segRes.file, segRes.sizeBytes, segRes.contentType)
        }
    }

    private suspend fun resolveAesKey(
        config: Config,
        keyUri: String,
        keyCache: ConcurrentHashMap<String, ByteArray>,
        keyLocks: ConcurrentHashMap<String, Mutex>,
        shouldContinue: () -> Boolean,
        onWatchStart: ((ActiveCallWatch) -> Unit)? = null,
        onWatchEnd: ((ActiveCallWatch) -> Unit)? = null,
        httpClient: OkHttpClient = client
    ): BytesResult {
        keyCache[keyUri]?.let { return BytesResult.Ok(it) }
        val lock = keyLocks.computeIfAbsent(keyUri) { Mutex() }
        return lock.withLock {
            keyCache[keyUri]?.let { return@withLock BytesResult.Ok(it) }
            val fetched = fetchKeyBytesWithRetry(
                downloadId = config.downloadId,
                url = keyUri,
                allowHttp = config.allowInsecureHttp,
                headers = config.extraHeaders,
                shouldContinue = shouldContinue,
                onWatchStart = onWatchStart,
                onWatchEnd = onWatchEnd,
                httpClient = httpClient
            )
            if (fetched is BytesResult.Ok) {
                keyCache[keyUri] = fetched.bytes
            }
            fetched
        }
    }
    private suspend fun appendFileWithRate(
        raf: RandomAccessFile,
        sourceFile: File,
        acquireRate: suspend (Int) -> Unit,
        shouldContinue: () -> Boolean,
        onDelta: suspend (Int) -> Unit
    ): Boolean {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        FileInputStream(sourceFile).use { input ->
            while (true) {
                if (!shouldContinue() || !coroutineContext.isActive) return false
                val read = input.read(buffer)
                if (read == -1) break
                acquireRate(read)
                if (!shouldContinue() || !coroutineContext.isActive) return false
                raf.write(buffer, 0, read)
                onDelta(read)
            }
        }
        return true
    }

    private fun readSampleHeader(file: File, maxBytes: Int): ByteArray = runCatching {
        val len = minOf(file.length(), maxBytes.toLong()).toInt().coerceAtLeast(0)
        if (len == 0) return ByteArray(0)
        val out = ByteArray(len)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < len) {
                val r = input.read(out, offset, len - offset)
                if (r == -1) break
                offset += r
            }
            if (offset == len) out else out.copyOf(offset)
        }
    }.getOrDefault(ByteArray(0))

    private fun detectContainer(
        media: HlsPlaylist.Media,
        mediaUrl: String = ""
    ): Triple<String, String, FileCategory> {
        val firstRaw = media.segments.firstOrNull()?.url?.lowercase(Locale.US).orEmpty()
        val firstPath = firstRaw.substringBefore('?').substringBefore('#')
        val combined = "$mediaUrl ${media.initMapUrl.orEmpty()} $firstRaw".lowercase(Locale.US)
        val isAudioHint = combined.contains("sndcdn.com") ||
                combined.contains("soundcloud.com") ||
                combined.contains("hls_aac") ||
                combined.contains("hls_mp3") ||
                combined.contains("hls_opus") ||
                combined.contains("aac_") ||
                combined.contains("/aac/") ||
                combined.contains("/audio/") ||
                combined.contains("audio_only") ||
                combined.contains("audio-only")

        if (firstPath.endsWith(".mp3") || combined.contains(".mp3") || combined.contains("hls_mp3")) {
            return Triple("mp3", "audio/mpeg", FileCategory.AUDIO)
        }
        if (firstPath.endsWith(".ogg") || firstPath.endsWith(".opus") || combined.contains("opus")) {
            return Triple("ogg", "audio/ogg", FileCategory.AUDIO)
        }
        if (!media.initMapUrl.isNullOrBlank()) {
            return if (isAudioHint) {
                Triple("m4a", "audio/mp4", FileCategory.AUDIO)
            } else {
                Triple("mp4", "video/mp4", FileCategory.VIDEO)
            }
        }
        return when {
            firstPath.endsWith(".m4a") -> Triple("m4a", "audio/mp4", FileCategory.AUDIO)
            firstPath.endsWith(".aac") -> Triple("aac", "audio/aac", FileCategory.AUDIO)
            firstPath.endsWith(".m4s") || firstPath.endsWith(".mp4") -> {
                if (isAudioHint) Triple("m4a", "audio/mp4", FileCategory.AUDIO)
                else Triple("mp4", "video/mp4", FileCategory.VIDEO)
            }
            isAudioHint -> Triple("m4a", "audio/mp4", FileCategory.AUDIO)
            else -> Triple("ts", "video/mp2t", FileCategory.VIDEO)
        }
    }

    private fun detectContainerFromSample(
        bytes: ByteArray,
        contentType: String?
    ): Triple<String, String, FileCategory>? {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        when (mime) {
            "audio/mpeg", "audio/mp3" -> return Triple("mp3", "audio/mpeg", FileCategory.AUDIO)
            "audio/aac", "audio/aacp" -> return Triple("aac", "audio/aac", FileCategory.AUDIO)
            "audio/ogg", "audio/opus" -> return Triple("ogg", "audio/ogg", FileCategory.AUDIO)
            "audio/mp4" -> return Triple("m4a", "audio/mp4", FileCategory.AUDIO)
        }

        if (bytes.size < 4) return null

        // MPEG-TS sync byte (0x47 repeated every 188 bytes)
        if (bytes[0] == 0x47.toByte() && (bytes.size < 189 || bytes[188] == 0x47.toByte())) {
            return Triple("ts", "video/mp2t", FileCategory.VIDEO)
        }
        // ID3 tag header -> MP3
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
            return Triple("mp3", "audio/mpeg", FileCategory.AUDIO)
        }
        // Ogg / Opus container
        if (bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
            bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
        ) {
            return Triple("ogg", "audio/ogg", FileCategory.AUDIO)
        }
        // ISO BMFF / fMP4 box
        if (bytes.size >= 8) {
            val box = String(bytes, 4, 4, Charsets.US_ASCII)
            if (box == "ftyp" || box == "styp" || box == "moof") {
                return if (isAudioOnlyMp4Init(bytes)) {
                    Triple("m4a", "audio/mp4", FileCategory.AUDIO)
                } else {
                    Triple("mp4", "video/mp4", FileCategory.VIDEO)
                }
            }
        }
        // Scan first 512 bytes for MPEG Audio (MP3) or AAC ADTS frame sync (handles leading padding)
        val limit = minOf(bytes.size - 2, 512)
        for (i in 0 until limit) {
            if (bytes[i] == 0xFF.toByte()) {
                val b1 = bytes[i + 1].toInt() and 0xFF
                val version = (b1 and 0x18) ushr 3
                val layer = (b1 and 0x06) ushr 1
                if ((b1 and 0xE0) == 0xE0 && version != 1) {
                    return if (layer == 0) {
                        Triple("aac", "audio/aac", FileCategory.AUDIO)
                    } else {
                        Triple("mp3", "audio/mpeg", FileCategory.AUDIO)
                    }
                }
            }
        }
        return null
    }

    private fun isAudioOnlyMp4Init(bytes: ByteArray): Boolean {
        if (bytes.size < 32) return false
        val ascii = String(bytes, 0, minOf(bytes.size, 8192), Charsets.ISO_8859_1)
        val hasAudio = ascii.contains("soun") || ascii.contains("mp4a") || ascii.contains("Opus") || ascii.contains("M4A ")
        val hasVideo = ascii.contains("vide") || ascii.contains("avc1") || ascii.contains("hvc1") ||
                ascii.contains("hev1") || ascii.contains("vp09") || ascii.contains("av01")
        return hasAudio && !hasVideo
    }

    private fun buildPlayableFileName(initialName: String, targetExt: String): String {
        val clean = FileNameSanitizer.sanitize(initialName)
        val dot = clean.lastIndexOf('.')
        val stem = if (dot > 0) clean.substring(0, dot) else clean
        val currentExt = if (dot > 0 && dot < clean.length - 1) clean.substring(dot + 1).lowercase(Locale.US) else ""
        val finalName = when {
            currentExt == targetExt -> clean
            currentExt.isEmpty() || currentExt in setOf("m3u8", "m3u", "bin", "ts", "mp4", "m4s", "aac", "mp3", "ogg", "m4a") ->
                "$stem.$targetExt"
            else -> "$clean.$targetExt"
        }
        return FileNameSanitizer.sanitize(finalName)
    }

    private fun createAes128DecryptCipher(
        key: ByteArray,
        ivHex: String?,
        mediaSequence: Long
    ): Cipher {
        val iv = parseIv(ivHex, mediaSequence)
        return Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
    }

    private fun parseIv(ivHex: String?, mediaSequence: Long): ByteArray {
        val iv = ByteArray(16)
        if (!ivHex.isNullOrBlank()) {
            val clean = ivHex.trim().removePrefix("0x").removePrefix("0X").padStart(32, '0')
            if (clean.length >= 32) {
                for (i in 0 until 16) {
                    val hi = Character.digit(clean[i * 2], 16)
                    val lo = Character.digit(clean[i * 2 + 1], 16)
                    iv[i] = (((hi.coerceAtLeast(0)) shl 4) or lo.coerceAtLeast(0)).toByte()
                }
                return iv
            }
        }
        var seq = mediaSequence
        for (i in 15 downTo 8) {
            iv[i] = (seq and 0xFF).toByte()
            seq = seq ushr 8
        }
        return iv
    }

    private sealed interface FetchResult {
        data class Ok(val finalUrl: String, val text: String) : FetchResult
        data object Paused : FetchResult
        data class Failed(val error: AppError) : FetchResult
    }

    private sealed interface BytesResult {
        data class Ok(val bytes: ByteArray) : BytesResult
        data object Paused : BytesResult
        data class Failed(val error: AppError) : BytesResult
    }

    private sealed interface FileResult {
        data class Ok(val file: File, val sizeBytes: Long, val contentType: String?) : FileResult
        data object Paused : FileResult
        data class Failed(val error: AppError) : FileResult
    }

    private sealed interface PreparedSegmentResult {
        data class Ok(val file: File, val sizeBytes: Long, val contentType: String?) : PreparedSegmentResult
        data object Paused : PreparedSegmentResult
        data class Failed(val error: AppError) : PreparedSegmentResult
    }
    private fun fetchText(
        downloadId: Long,
        url: String,
        allowHttp: Boolean,
        headers: Map<String, String>,
        shouldContinue: () -> Boolean,
        httpClient: OkHttpClient = client
    ): FetchResult {
        if (!shouldContinue()) return FetchResult.Paused
        val reqBuilder = Request.Builder()
            .url(url)
            .tag(AllowHttpTag::class.java, AllowHttpTag(allowHttp))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val call = httpClient.newCall(reqBuilder.build())
        activeCalls.register(downloadId, call)
        return try {
            call.execute().use { resp ->
                if (!shouldContinue()) return FetchResult.Paused
                if (!resp.isSuccessful) {
                    return FetchResult.Failed(CapabilityProber.mapHttpFailure(resp.code))
                }
                val body = resp.body ?: return FetchResult.Failed(
                    AppError(ErrorClass.TRANSIENT, "hls_empty_manifest", "Empty HLS playlist.")
                )
                val out = ByteArrayOutputStream(16 * 1024)
                val chunk = ByteArray(16 * 1024)
                var total = 0
                body.byteStream().use { input ->
                    while (true) {
                        if (!shouldContinue()) return FetchResult.Paused
                        val read = input.read(chunk)
                        if (read == -1) break
                        total += read
                        if (total > MAX_MANIFEST_BYTES) {
                            return FetchResult.Failed(
                                AppError(ErrorClass.PERMANENT, "hls_manifest_too_large", "HLS playlist is too large.")
                            )
                        }
                        out.write(chunk, 0, read)
                    }
                }
                if (total == 0) {
                    return FetchResult.Failed(
                        AppError(ErrorClass.TRANSIENT, "hls_empty_manifest", "Empty HLS playlist.")
                    )
                }
                FetchResult.Ok(resp.request.url.toString(), out.toByteArray().toString(Charsets.UTF_8))
            }
        } catch (e: CleartextPolicyException) {
            FetchResult.Failed(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
        } catch (e: Exception) {
            if (!shouldContinue() || call.isCanceled()) FetchResult.Paused
            else FetchResult.Failed(AppError(ErrorClass.TRANSIENT, "hls_manifest_io", "Could not fetch HLS playlist."))
        } finally {
            activeCalls.unregister(downloadId, call)
        }
    }
    private suspend fun fetchKeyBytesWithRetry(
        downloadId: Long,
        url: String,
        allowHttp: Boolean,
        headers: Map<String, String>,
        shouldContinue: () -> Boolean,
        onWatchStart: ((ActiveCallWatch) -> Unit)? = null,
        onWatchEnd: ((ActiveCallWatch) -> Unit)? = null,
        httpClient: OkHttpClient = client
    ): BytesResult {
        var lastError: AppError? = null
        repeat(MAX_SEGMENT_RETRIES) { attempt ->
            if (!shouldContinue() || !coroutineContext.isActive) return BytesResult.Paused
            if (attempt > 0) {
                delay(300L * attempt)
                if (!shouldContinue() || !coroutineContext.isActive) return BytesResult.Paused
            }
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
                .tag(AllowHttpTag::class.java, AllowHttpTag(allowHttp))
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            val call = httpClient.newCall(reqBuilder.build())
            val watch = if (onWatchStart != null) {
                ActiveCallWatch(watchIdSeq.incrementAndGet(), call, -1)
            } else {
                null
            }
            activeCalls.register(downloadId, call)
            if (watch != null) onWatchStart?.invoke(watch)
            try {
                watch?.beginNetworkWait(HLS_STALL_CONNECT_TIMEOUT_MS)
                val response = try {
                    call.execute()
                } finally {
                    watch?.endNetworkWait()
                }
                response.use { resp ->
                    if (!shouldContinue()) return BytesResult.Paused
                    if (resp.isSuccessful) {
                        val body = resp.body
                        if (body != null) {
                            val out = ByteArrayOutputStream(32)
                            val buf = ByteArray(256)
                            var total = 0
                            body.byteStream().use { input ->
                                while (true) {
                                    if (!shouldContinue()) return BytesResult.Paused
                                    watch?.beginNetworkWait(HLS_STALL_READ_TIMEOUT_MS)
                                    val read = try {
                                        input.read(buf)
                                    } finally {
                                        watch?.endNetworkWait()
                                    }
                                    if (read == -1) break
                                    total += read
                                    if (total > MAX_KEY_BYTES) {
                                        return BytesResult.Failed(
                                            AppError(ErrorClass.PERMANENT, "hls_invalid_key", "HLS decryption key is invalid.")
                                        )
                                    }
                                    out.write(buf, 0, read)
                                }
                            }
                            if (!shouldContinue()) return BytesResult.Paused
                            return BytesResult.Ok(out.toByteArray())
                        }
                        lastError = AppError(ErrorClass.TRANSIENT, "hls_empty_key", "Empty HLS key response.")
                    } else {
                        val err = CapabilityProber.mapHttpFailure(resp.code)
                        if (err.errorClass != ErrorClass.TRANSIENT) return BytesResult.Failed(err)
                        lastError = err
                    }
                }
            } catch (e: CancellationException) {
                if (!shouldContinue()) return BytesResult.Paused else throw e
            } catch (e: CleartextPolicyException) {
                return BytesResult.Failed(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
            } catch (e: Exception) {
                if (!shouldContinue()) return BytesResult.Paused
                if (watch?.stalled?.get() == true) {
                    lastError = AppError(ErrorClass.TRANSIENT, "hls_key_stalled", "HLS key fetch stalled.")
                } else if (call.isCanceled()) {
                    return BytesResult.Paused
                } else {
                    lastError = AppError(ErrorClass.TRANSIENT, "hls_key_io", "Connection interrupted while fetching key.")
                }
            } finally {
                watch?.endNetworkWait()
                if (watch != null) onWatchEnd?.invoke(watch)
                activeCalls.unregister(downloadId, call)
            }
        }
        return BytesResult.Failed(
            lastError ?: AppError(ErrorClass.TRANSIENT, "hls_key_failed", "Failed to download HLS key.")
        )
    }

    private suspend fun fetchStreamToFileWithRetry(
        downloadId: Long,
        url: String,
        allowHttp: Boolean,
        headers: Map<String, String>,
        byteRangeStart: Long?,
        byteRangeLength: Long?,
        targetFile: File,
        aesKey: ByteArray?,
        aesIvHex: String?,
        mediaSequence: Long,
        shouldContinue: () -> Boolean,
        segmentIndex: Int = -1,
        onWatchStart: ((ActiveCallWatch) -> Unit)? = null,
        onWatchEnd: ((ActiveCallWatch) -> Unit)? = null,
        httpClient: OkHttpClient = client
    ): FileResult {
        var lastError: AppError? = null
        repeat(MAX_SEGMENT_RETRIES) { attempt ->
            if (!shouldContinue() || !coroutineContext.isActive) return FileResult.Paused
            if (attempt > 0) {
                delay(300L * attempt)
                if (!shouldContinue() || !coroutineContext.isActive) return FileResult.Paused
            }
            if (targetFile.exists()) runCatching { targetFile.delete() }

            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
                .tag(AllowHttpTag::class.java, AllowHttpTag(allowHttp))
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            if (byteRangeStart != null && byteRangeLength != null && byteRangeLength > 0L) {
                reqBuilder.header("Range", "bytes=$byteRangeStart-${byteRangeStart + byteRangeLength - 1}")
            }

            val call = httpClient.newCall(reqBuilder.build())
            val watch = if (onWatchStart != null) {
                ActiveCallWatch(watchIdSeq.incrementAndGet(), call, segmentIndex)
            } else {
                null
            }
            activeCalls.register(downloadId, call)
            if (watch != null) onWatchStart?.invoke(watch)
            try {
                watch?.beginNetworkWait(HLS_STALL_CONNECT_TIMEOUT_MS)
                val response = try {
                    call.execute()
                } finally {
                    watch?.endNetworkWait()
                }
                response.use { resp ->
                    if (!shouldContinue()) return FileResult.Paused
                    if (resp.isSuccessful || resp.code == 206) {
                        val body = resp.body
                        if (body != null) {
                            val expectedLen = body.contentLength()
                            val cipher = if (aesKey != null) {
                                createAes128DecryptCipher(aesKey, aesIvHex, mediaSequence)
                            } else {
                                null
                            }
                            val chunk = ByteArray(STREAM_BUFFER_BYTES)
                            var rawReadTotal = 0L
                            var writtenOnDisk = 0L
                            var pausedMidStream = false

                            body.byteStream().use { input ->
                                FileOutputStream(targetFile).use { out ->
                                    while (true) {
                                        if (!shouldContinue()) {
                                            pausedMidStream = true
                                            break
                                        }
                                        watch?.beginNetworkWait(HLS_STALL_READ_TIMEOUT_MS)
                                        val read = try {
                                            input.read(chunk)
                                        } finally {
                                            watch?.endNetworkWait()
                                        }
                                        if (read == -1) break
                                        rawReadTotal += read
                                        if (cipher != null) {
                                            val plain = cipher.update(chunk, 0, read)
                                            if (plain != null && plain.isNotEmpty()) {
                                                out.write(plain)
                                                writtenOnDisk += plain.size
                                            }
                                        } else {
                                            out.write(chunk, 0, read)
                                            writtenOnDisk += read
                                        }
                                    }
                                    if (!pausedMidStream && shouldContinue()) {
                                        if (expectedLen >= 0L && rawReadTotal < expectedLen) {
                                            throw java.io.EOFException("Truncated HLS segment ($rawReadTotal < $expectedLen)")
                                        }
                                        if (cipher != null) {
                                            val finalBlock = cipher.doFinal()
                                            if (finalBlock != null && finalBlock.isNotEmpty()) {
                                                out.write(finalBlock)
                                                writtenOnDisk += finalBlock.size
                                            }
                                        }
                                        out.flush()
                                    }
                                }
                            }

                            if (pausedMidStream || !shouldContinue()) {
                                runCatching { targetFile.delete() }
                                return FileResult.Paused
                            }
                            return FileResult.Ok(targetFile, writtenOnDisk, resp.header("Content-Type"))
                        }
                        lastError = AppError(ErrorClass.TRANSIENT, "hls_empty_seg", "Empty HLS segment.")
                    } else {
                        val err = CapabilityProber.mapHttpFailure(resp.code)
                        if (err.errorClass != ErrorClass.TRANSIENT) {
                            return FileResult.Failed(err)
                        }
                        lastError = err
                    }
                }
            } catch (e: CancellationException) {
                runCatching { targetFile.delete() }
                if (!shouldContinue()) return FileResult.Paused else throw e
            } catch (e: CleartextPolicyException) {
                runCatching { targetFile.delete() }
                return FileResult.Failed(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
            } catch (e: GeneralSecurityException) {
                runCatching { targetFile.delete() }
                RedactingLogger.e(TAG, "HLS AES-128 decrypt failed: ${e.javaClass.simpleName}")
                return FileResult.Failed(
                    AppError(ErrorClass.PERMANENT, "hls_decrypt_failed", "Failed to decrypt HLS video segment.")
                )
            } catch (e: Exception) {
                runCatching { targetFile.delete() }
                if (!shouldContinue()) return FileResult.Paused
                if (watch?.stalled?.get() == true) {
                    lastError = AppError(ErrorClass.TRANSIENT, "hls_seg_stalled", "HLS segment stalled.")
                } else if (call.isCanceled()) {
                    return FileResult.Paused
                } else {
                    lastError = AppError(ErrorClass.TRANSIENT, "hls_seg_io", "Connection interrupted while fetching segment.")
                }
            } finally {
                watch?.endNetworkWait()
                if (watch != null) onWatchEnd?.invoke(watch)
                activeCalls.unregister(downloadId, call)
            }
        }
        runCatching { targetFile.delete() }
        return FileResult.Failed(
            lastError ?: AppError(ErrorClass.TRANSIENT, "hls_seg_failed", "Failed to download HLS segment.")
        )
    }

    private fun readResumeState(file: File): ResumeState? = runCatching {
        if (!file.exists()) return null
        val lines = file.readLines()
        if (lines.size < 3) return null
        val url = lines[0].trim()
        val idx = lines[1].trim().toIntOrNull() ?: return null
        val bytes = lines[2].trim().toLongOrNull() ?: return null
        if (url.isBlank() || idx < 0 || bytes < 0L) null else ResumeState(url, idx, bytes)
    }.getOrNull()

    private fun writeResumeState(file: File, state: ResumeState) {
        val content = "${state.mediaPlaylistUrl}\n${state.nextSegmentIndex}\n${state.bytesWritten}\n"
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(file)) {
                file.writeText(content)
                tmp.delete()
            }
        }
    }
}
