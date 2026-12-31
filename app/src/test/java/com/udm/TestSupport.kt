package com.udm

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.udm.common.AppDispatchers
import com.udm.common.SampleGranularity
import com.udm.common.SegmentStatus
import com.udm.data.AggregateRow
import com.udm.data.AnalyticsDao
import com.udm.data.CheckpointDao
import com.udm.data.DownloadEventLogEntity
import com.udm.data.DownloadSegmentEntity
import com.udm.data.NetworkUsageRow
import com.udm.data.SegmentDao
import com.udm.data.SpeedSampleEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal fun testDispatchers(): AppDispatchers = AppDispatchers(
    io = Dispatchers.IO,
    default = Dispatchers.Default,
    main = Dispatchers.Unconfined,
    transfer = Dispatchers.IO
)

internal data class RecordedHttpRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
    val connectionId: Int,
    val requestIndexOnConnection: Int
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.US)]
}

internal data class TestHttpResponse(
    val code: Int = 200,
    val reason: String = defaultReason(code),
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    val overrideContentLength: Long? = null,
    val closeConnection: Boolean = false,
    val bodyWriter: ((OutputStream) -> Unit)? = null
) {
    companion object {
        fun defaultReason(code: Int): String = when (code) {
            200 -> "OK"
            206 -> "Partial Content"
            302 -> "Found"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            407 -> "Proxy Authentication Required"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "Status"
        }
    }
}

/**
 * Lightweight HTTP/1.1 test server built purely on JDK ServerSocket with Keep-Alive support,
 * connection counting, and optional streaming body writers.
 */
internal class LocalHttpTestServer(
    private val handler: (RecordedHttpRequest) -> TestHttpResponse
) : Closeable {

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val activeSockets = CopyOnWriteArrayList<Socket>()
    private val connectionCounter = AtomicInteger(0)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "tylos-test-http").apply { isDaemon = true }
    }

    val port: Int get() = serverSocket.localPort
    val baseUrl: String get() = "http://127.0.0.1:$port"
    val acceptedConnections: Int get() = connectionCounter.get()
    val requests = CopyOnWriteArrayList<RecordedHttpRequest>()

    init {
        executor.execute {
            while (!closed.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                if (closed.get()) {
                    runCatching { socket.close() }
                    break
                }
                val connId = connectionCounter.incrementAndGet()
                activeSockets.add(socket)
                executor.execute { handleConnection(socket, connId) }
            }
        }
    }

    fun url(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return "$baseUrl$normalized"
    }

    private fun handleConnection(socket: Socket, connId: Int) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            var reqIndex = 0
            while (!closed.get() && !socket.isClosed) {
                val requestLine = readAsciiLine(input) ?: break
                if (requestLine.isBlank()) continue
                val parts = requestLine.split(' ')
                if (parts.size < 2) break
                val method = parts[0]
                val target = parts[1]

                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: return
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase(Locale.US)
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                val reqContentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                if (reqContentLength > 0L) {
                    var toSkip = reqContentLength
                    val skipBuf = ByteArray(4096)
                    while (toSkip > 0L) {
                        val n = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                        if (n == -1) return
                        toSkip -= n
                    }
                }

                reqIndex++
                val recorded = RecordedHttpRequest(
                    method = method,
                    target = target,
                    headers = headers,
                    connectionId = connId,
                    requestIndexOnConnection = reqIndex
                )
                requests.add(recorded)

                val response = handler(recorded)
                val clientWantsClose = headers["connection"]?.equals("close", ignoreCase = true) == true
                val shouldClose = response.closeConnection || clientWantsClose

                val headerBuilder = StringBuilder()
                headerBuilder.append("HTTP/1.1 ${response.code} ${response.reason}\r\n")

                val hasExplicitLength = response.headers.keys.any { it.equals("Content-Length", ignoreCase = true) }
                val hasTransferEncoding = response.headers.keys.any { it.equals("Transfer-Encoding", ignoreCase = true) }
                val hasConnectionHeader = response.headers.keys.any { it.equals("Connection", ignoreCase = true) }

                response.headers.forEach { (k, v) ->
                    headerBuilder.append("$k: $v\r\n")
                }
                if (!hasExplicitLength && !hasTransferEncoding) {
                    val length = response.overrideContentLength ?: response.body.size.toLong()
                    headerBuilder.append("Content-Length: $length\r\n")
                }
                if (!hasConnectionHeader) {
                    headerBuilder.append("Connection: ${if (shouldClose) "close" else "keep-alive"}\r\n")
                }
                headerBuilder.append("\r\n")

                output.write(headerBuilder.toString().toByteArray(Charsets.ISO_8859_1))
                if (!method.equals("HEAD", ignoreCase = true)) {
                    if (response.bodyWriter != null) {
                        output.flush()
                        response.bodyWriter.invoke(output)
                    } else if (response.body.isNotEmpty()) {
                        output.write(response.body)
                    }
                }
                output.flush()

                if (shouldClose) break
            }
        } catch (_: IOException) {
            // Expected when client cancels or server closes during test teardown.
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sb.isEmpty() && prev == -1) null else sb.toString()
            }
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        executor.shutdownNow()
    }
}

internal class FakeCheckpointDao(
    private val onBeforeCheckpoint: ((List<DownloadProgress>, List<SegmentProgress>) -> Unit)? = null
) : CheckpointDao() {
    val downloadCheckpoints = CopyOnWriteArrayList<DownloadProgress>()
    val segmentCheckpoints = CopyOnWriteArrayList<SegmentProgress>()
    val latestDownloadBytes = LinkedHashMap<Long, Long>()
    val latestSegmentBytes = LinkedHashMap<Long, Long>()
    private val lock = Any()

    override suspend fun updateDownload(
        downloadId: Long,
        downloadedBytes: Long,
        ownerToken: String?
    ): Int {
        synchronized(lock) {
            latestDownloadBytes[downloadId] = downloadedBytes
        }
        return 1
    }

    override suspend fun updateSegment(segmentId: Long, currentByte: Long): Int {
        synchronized(lock) {
            val prev = latestSegmentBytes[segmentId] ?: 0L
            latestSegmentBytes[segmentId] = maxOf(prev, currentByte)
        }
        return 1
    }

    override suspend fun checkpoint(
        downloads: List<DownloadProgress>,
        segments: List<SegmentProgress>
    ) {
        onBeforeCheckpoint?.invoke(downloads, segments)
        downloadCheckpoints.addAll(downloads)
        segmentCheckpoints.addAll(segments)
        super.checkpoint(downloads, segments)
    }
}

internal class FakeAnalyticsDao : AnalyticsDao() {
    val samples = CopyOnWriteArrayList<SpeedSampleEntity>()
    val events = CopyOnWriteArrayList<DownloadEventLogEntity>()
    private val idGen = AtomicLong(1L)

    override suspend fun insertSample(sample: SpeedSampleEntity) {
        samples.add(sample)
    }

    override suspend fun insertSamples(samples: List<SpeedSampleEntity>) {
        this.samples.addAll(samples)
    }

    override suspend fun insertEvent(event: DownloadEventLogEntity): Long {
        val id = idGen.getAndIncrement()
        events.add(event.copy(id = id))
        return id
    }

    override suspend fun deleteSamplesBefore(before: Long, granularity: SampleGranularity): Int {
        val beforeSize = samples.size
        samples.removeIf { it.timestamp < before && it.granularity == granularity }
        return beforeSize - samples.size
    }

    override suspend fun purgeAllSamplesBefore(beforeEpochMs: Long): Int {
        val beforeSize = samples.size
        samples.removeIf { it.timestamp < beforeEpochMs }
        return beforeSize - samples.size
    }

    override suspend fun getSecondSamplesOlderThan(olderThan: Long): List<SpeedSampleEntity> =
        samples.filter { it.timestamp < olderThan && it.granularity == SampleGranularity.SECOND }

    override suspend fun aggregateCandidates(beforeEpochMs: Long): List<AggregateRow> = emptyList()

    override suspend fun speedHistory(
        downloadId: Long,
        granularity: SampleGranularity,
        limit: Int
    ): List<SpeedSampleEntity> = samples
        .filter { it.downloadId == downloadId && it.granularity == granularity }
        .sortedBy { it.timestamp }
        .takeLast(limit)

    override fun observeSamplesForDownload(downloadId: Long): Flow<List<SpeedSampleEntity>> =
        MutableStateFlow(samples.filter { it.downloadId == downloadId })

    override suspend fun averageSpeed(downloadId: Long, from: Long, to: Long): Long {
        val filtered = samples.filter { it.downloadId == downloadId && it.timestamp in from..to }
        return if (filtered.isEmpty()) 0L else filtered.map { it.bytesPerSecond }.average().toLong()
    }

    override fun observeOverallPeakSpeed(): Flow<Long> = MutableStateFlow(0L)
    override fun observePeakSpeedSince(sinceMs: Long): Flow<Long> = MutableStateFlow(0L)
    override fun observeOverallAverageSpeed(): Flow<Long> = MutableStateFlow(0L)
    override fun observeAverageSpeedSince(sinceMs: Long): Flow<Long> = MutableStateFlow(0L)
    override fun observeBytesByNetworkType(): Flow<List<NetworkUsageRow>> = MutableStateFlow(emptyList())
    override fun observeBytesByNetworkTypeSince(sinceMs: Long): Flow<List<NetworkUsageRow>> = MutableStateFlow(emptyList())

    override suspend fun clearAllSamples(): Int {
        val count = samples.size
        samples.clear()
        return count
    }

    override fun pagedEventLog(): PagingSource<Int, DownloadEventLogEntity> = EmptyPagingSource()
    override fun pagedEventLogForDownload(downloadId: Long): PagingSource<Int, DownloadEventLogEntity> = EmptyPagingSource()

    override suspend fun getEventsPaged(limit: Int, offset: Int): List<DownloadEventLogEntity> =
        events.sortedByDescending { it.timestamp }.drop(offset).take(limit)

    override fun observeRecentEvents(limit: Int): Flow<List<DownloadEventLogEntity>> =
        MutableStateFlow(events.sortedByDescending { it.timestamp }.take(limit))

    override suspend fun deleteEventsBefore(before: Long): Int {
        val beforeSize = events.size
        events.removeIf { it.timestamp < before }
        return beforeSize - events.size
    }

    override suspend fun clearAllEvents(): Int {
        val count = events.size
        events.clear()
        return count
    }

    private class EmptyPagingSource<T : Any> : PagingSource<Int, T>() {
        override fun getRefreshKey(state: PagingState<Int, T>): Int? = null
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> =
            LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
    }
}

internal class FakeSegmentDao(initial: List<DownloadSegmentEntity> = emptyList()) : SegmentDao() {
    private val lock = Any()
    private val idGen = AtomicLong(1L)
    private val rows = LinkedHashMap<Long, DownloadSegmentEntity>()
    private val state = MutableStateFlow<List<DownloadSegmentEntity>>(emptyList())

    init {
        initial.forEach { seg ->
            val id = if (seg.id > 0L) {
                idGen.updateAndGet { cur -> maxOf(cur, seg.id + 1L) }
                seg.id
            } else {
                idGen.getAndIncrement()
            }
            rows[id] = seg.copy(id = id)
        }
        publishLocked()
    }

    private fun publishLocked() {
        state.value = rows.values.sortedBy { it.index }
    }

    override suspend fun getForDownload(downloadId: Long): List<DownloadSegmentEntity> = synchronized(lock) {
        rows.values.filter { it.downloadId == downloadId }.sortedBy { it.index }
    }

    override fun observeForDownload(downloadId: Long): Flow<List<DownloadSegmentEntity>> =
        state.map { list -> list.filter { it.downloadId == downloadId }.sortedBy { it.index } }

    override suspend fun insertAll(segments: List<DownloadSegmentEntity>) {
        synchronized(lock) {
            segments.forEach { seg ->
                val id = if (seg.id > 0L) {
                    idGen.updateAndGet { cur -> maxOf(cur, seg.id + 1L) }
                    seg.id
                } else {
                    idGen.getAndIncrement()
                }
                rows[id] = seg.copy(id = id)
            }
            publishLocked()
        }
    }

    override suspend fun insert(segment: DownloadSegmentEntity): Long = synchronized(lock) {
        val id = if (segment.id > 0L) {
            idGen.updateAndGet { cur -> maxOf(cur, segment.id + 1L) }
            segment.id
        } else {
            idGen.getAndIncrement()
        }
        rows[id] = segment.copy(id = id)
        publishLocked()
        id
    }

    override suspend fun updateProgress(id: Long, currentByte: Long) {
        synchronized(lock) {
            val cur = rows[id] ?: return
            if (currentByte > cur.currentByte) {
                rows[id] = cur.copy(currentByte = currentByte)
                publishLocked()
            }
        }
    }

    override suspend fun updateStatus(id: Long, status: SegmentStatus) {
        synchronized(lock) {
            val cur = rows[id] ?: return
            rows[id] = cur.copy(status = status)
            publishLocked()
        }
    }

    override suspend fun markDone(id: Long, currentByte: Long) {
        synchronized(lock) {
            val cur = rows[id] ?: return
            rows[id] = cur.copy(
                currentByte = maxOf(cur.currentByte, currentByte),
                status = SegmentStatus.DONE
            )
            publishLocked()
        }
    }

    override suspend fun shrinkEndByteIfSafe(id: Long, newEnd: Long, expectedEnd: Long): Int = synchronized(lock) {
        val cur = rows[id] ?: return 0
        if (cur.endByte == expectedEnd && cur.currentByte <= newEnd) {
            rows[id] = cur.copy(endByte = newEnd)
            publishLocked()
            1
        } else {
            0
        }
    }

    override suspend fun totalDownloadedBytes(downloadId: Long): Long = synchronized(lock) {
        rows.values
            .filter { it.downloadId == downloadId }
            .sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
    }

    override suspend fun maxIndex(downloadId: Long): Int? = synchronized(lock) {
        rows.values.filter { it.downloadId == downloadId }.maxOfOrNull { it.index }
    }

    override suspend fun count(downloadId: Long): Int = synchronized(lock) {
        rows.values.count { it.downloadId == downloadId }
    }

    override suspend fun deleteForDownload(downloadId: Long) {
        synchronized(lock) {
            rows.entries.removeIf { it.value.downloadId == downloadId }
            publishLocked()
        }
    }
}