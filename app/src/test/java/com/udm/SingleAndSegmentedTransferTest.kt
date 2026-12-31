package com.udm

import com.udm.common.ErrorClass
import com.udm.common.SegmentStatus
import com.udm.data.DownloadSegmentEntity
import com.udm.download.ActiveTransferRegistry
import com.udm.download.ConnectionBudget
import com.udm.download.PositionedStagingFile
import com.udm.download.ProgressAggregator
import com.udm.download.SegmentHandle
import com.udm.download.SegmentPlanner
import com.udm.download.SegmentWorker
import com.udm.download.SegmentedTransfer
import com.udm.download.SingleConnectionTransfer
import com.udm.download.TransferOutcome
import com.udm.network.HostProfileCache
import com.udm.network.HttpPolicyInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SingleAndSegmentedTransferTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildTestClient(): OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(8, 1, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(HttpPolicyInterceptor())
        .build()

    private fun deterministicBytes(size: Int): ByteArray = ByteArray(size) { i ->
        ((i * 31) xor (i ushr 8) xor 0x5A).toByte()
    }

    private fun parseRangeHeader(header: String?, totalLength: Long): Pair<Long, Long>? {
        val raw = header?.trim() ?: return null
        if (!raw.startsWith("bytes=", ignoreCase = true)) return null
        val spec = raw.substring(6).trim()
        val dash = spec.indexOf('-')
        if (dash <= 0) return null
        val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
        val endStr = spec.substring(dash + 1).trim()
        val end = if (endStr.isEmpty()) totalLength - 1L else endStr.toLongOrNull() ?: return null
        if (start < 0L || end < start || end >= totalLength) return null
        return start to end
    }

    // -------------------------------------------------------------------------
    // 1. SingleConnectionTransfer: 200 OK at effectiveStart == 0 vs > 0 (when requestStart == 0)
    // -------------------------------------------------------------------------

    @Test
    fun singleConnection_200Ok_completesAtZeroAndRestartsWhenEffectiveStartPositiveEvenIfRequestStartZero() = runBlocking {
        val payload = deterministicBytes(16 * 1024)
        val server = LocalHttpTestServer {
            TestHttpResponse(
                code = 200,
                headers = mapOf("ETag" to "\"v1\""),
                body = payload
            )
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val transfer = SingleConnectionTransfer(client, registry, budget)

            // Case A: fresh start (effectiveStart == 0) -> 200 OK completes normally.
            val freshFile = tempFolder.newFile("single_fresh.part")
            val reportedFresh = AtomicLong(0L)
            val outcomeFresh = RandomAccessFile(freshFile, "rw").use { raf ->
                transfer.runSuspend(
                    config = SingleConnectionTransfer.Config(
                        downloadId = 101L,
                        url = srv.url("/file.bin"),
                        allowInsecureHttp = true,
                        validator = "\"v1\"",
                        supportsRange = true,
                        extraHeaders = emptyMap(),
                        expectedETag = "\"v1\""
                    ),
                    raf = raf,
                    startBytes = 0L,
                    acquireRate = {},
                    shouldContinue = { true },
                    onBytes = { reportedFresh.set(it) }
                )
            }
            assertEquals(TransferOutcome.Completed, outcomeFresh)
            assertEquals(payload.size.toLong(), reportedFresh.get())
            assertArrayEquals(payload, freshFile.readBytes())
            assertEquals(0, budget.inUse)

            // Case B: resume from 2048 (< 4096 overlap, so requestStart == 0 but effectiveStart == 2048 > 0).
            // Server ignoring Range and returning 200 OK MUST trigger TransferOutcome.Restarted.
            val resumeFile = tempFolder.newFile("single_resume_200.part")
            resumeFile.writeBytes(payload.copyOfRange(0, 2048))
            val outcomeResume = RandomAccessFile(resumeFile, "rw").use { raf ->
                transfer.runSuspend(
                    config = SingleConnectionTransfer.Config(
                        downloadId = 102L,
                        url = srv.url("/file.bin"),
                        allowInsecureHttp = true,
                        validator = "\"v1\"",
                        supportsRange = true,
                        extraHeaders = emptyMap(),
                        expectedETag = "\"v1\""
                    ),
                    raf = raf,
                    startBytes = 2048L,
                    acquireRate = {},
                    shouldContinue = { true },
                    onBytes = {}
                )
            }
            assertEquals(TransferOutcome.Restarted, outcomeResume)
            assertEquals("bytes=0-", srv.requests.last().header("Range"))
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 2. SingleConnectionTransfer: Multi-slice 206 (ContinueSlice)
    // -------------------------------------------------------------------------

    @Test
    fun singleConnection_multiSlice206_continuesSlicesWithOverlapVerificationAndCompletes() = runBlocking {
        val payload = deterministicBytes(48 * 1024)
        val sliceSize = 16 * 1024L
        val server = LocalHttpTestServer { req ->
            val range = parseRangeHeader(req.header("Range"), payload.size.toLong())
            val start = range?.first ?: 0L
            // Serve at most 16KB past the effective resume point (or first 16KB when start == 0).
            val end = if (start == 0L) {
                minOf(sliceSize - 1L, payload.size - 1L)
            } else {
                minOf(start + 4096L + sliceSize - 1L, payload.size - 1L)
            }
            val slice = payload.copyOfRange(start.toInt(), end.toInt() + 1)
            TestHttpResponse(
                code = 206,
                headers = mapOf(
                    "Content-Range" to "bytes $start-$end/${payload.size}",
                    "ETag" to "\"slice-v1\""
                ),
                body = slice
            )
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val transfer = SingleConnectionTransfer(client, registry, budget)
            val file = tempFolder.newFile("single_slices.part")

            val outcome = RandomAccessFile(file, "rw").use { raf ->
                transfer.runSuspend(
                    config = SingleConnectionTransfer.Config(
                        downloadId = 103L,
                        url = srv.url("/sliced.bin"),
                        allowInsecureHttp = true,
                        validator = "\"slice-v1\"",
                        supportsRange = true,
                        extraHeaders = emptyMap(),
                        expectedETag = "\"slice-v1\""
                    ),
                    raf = raf,
                    startBytes = 0L,
                    acquireRate = {},
                    shouldContinue = { true },
                    onBytes = {}
                )
            }

            assertEquals(TransferOutcome.Completed, outcome)
            assertEquals(3, srv.requests.size)
            assertEquals(null, srv.requests[0].header("Range"))
            assertEquals("bytes=${16 * 1024 - 4096}-", srv.requests[1].header("Range"))
            assertEquals("bytes=${32 * 1024 - 4096}-", srv.requests[2].header("Range"))
            assertArrayEquals(payload, file.readBytes())
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 3. SingleConnectionTransfer: 4MB aligned overlap mismatch recovery
    // -------------------------------------------------------------------------

    @Test
    fun singleConnection_overlapMismatch_recoversFrom4MbAlignedBoundary() = runBlocking {
        val align = SegmentPlanner.LARGE_ALIGNMENT.toInt() // 4MB
        val resumeOffset = align + 8 * 1024
        val totalSize = align + 32 * 1024
        val payload = deterministicBytes(totalSize)

        val server = LocalHttpTestServer { req ->
            val (start, end) = parseRangeHeader(req.header("Range"), totalSize.toLong())
                ?: return@LocalHttpTestServer TestHttpResponse(code = 400)
            val slice = payload.copyOfRange(start.toInt(), end.toInt() + 1)
            // Simulate a buggy CDN returning shifted/corrupted data on unaligned Range requests.
            if (start % SegmentPlanner.LARGE_ALIGNMENT != 0L) {
                for (i in 0 until 16) slice[i] = (slice[i].toInt() xor 0xFF).toByte()
            }
            TestHttpResponse(
                code = 206,
                headers = mapOf(
                    "Content-Range" to "bytes $start-$end/$totalSize",
                    "ETag" to "\"align-single\""
                ),
                body = slice
            )
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val transfer = SingleConnectionTransfer(client, registry, budget)
            val file = tempFolder.newFile("single_4mb_align.part")
            file.writeBytes(payload.copyOfRange(0, resumeOffset))

            val outcome = RandomAccessFile(file, "rw").use { raf ->
                transfer.runSuspend(
                    config = SingleConnectionTransfer.Config(
                        downloadId = 104L,
                        url = srv.url("/large.bin"),
                        allowInsecureHttp = true,
                        validator = "\"align-single\"",
                        supportsRange = true,
                        extraHeaders = emptyMap(),
                        expectedETag = "\"align-single\""
                    ),
                    raf = raf,
                    startBytes = resumeOffset.toLong(),
                    acquireRate = {},
                    shouldContinue = { true },
                    onBytes = {}
                )
            }

            assertEquals(TransferOutcome.Completed, outcome)
            assertEquals(2, srv.requests.size)
            assertEquals("bytes=${resumeOffset - 4096}-", srv.requests[0].header("Range"))
            assertEquals("bytes=$align-", srv.requests[1].header("Range"))
            assertTrue(srv.requests[1].header("Connection").equals("close", ignoreCase = true))
            assertArrayEquals(payload, file.readBytes())
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 4. SegmentedTransfer: 4MB slice overlap mismatch recovery
    // -------------------------------------------------------------------------

    @Test
    fun segmentedTransfer_overlapMismatch_retriesFrom4MbSliceBoundaryAndCompletes() = runBlocking {
        val align = SegmentPlanner.LARGE_ALIGNMENT.toInt() // 4MB
        val resumeOffset = align + 8 * 1024
        val totalSize = align + 32 * 1024
        val payload = deterministicBytes(totalSize)

        val server = LocalHttpTestServer { req ->
            val (start, end) = parseRangeHeader(req.header("Range"), totalSize.toLong())
                ?: return@LocalHttpTestServer TestHttpResponse(code = 400)
            val slice = payload.copyOfRange(start.toInt(), end.toInt() + 1)
            if (start % SegmentPlanner.LARGE_ALIGNMENT != 0L) {
                for (i in 0 until 32) slice[i] = (slice[i].toInt() xor 0xAA).toByte()
            }
            TestHttpResponse(
                code = 206,
                headers = mapOf(
                    "Content-Range" to "bytes $start-$end/$totalSize",
                    "ETag" to "\"align-seg\""
                ),
                body = slice
            )
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val checkpointDao = FakeCheckpointDao()
            val analyticsDao = FakeAnalyticsDao()
            val aggregator = ProgressAggregator(checkpointDao, analyticsDao, testDispatchers())
            val hostProfiles = HostProfileCache()

            val initialSegments = listOf(
                DownloadSegmentEntity(
                    id = 1L,
                    downloadId = 201L,
                    index = 0,
                    startByte = 0L,
                    endByte = totalSize - 1L,
                    currentByte = resumeOffset.toLong(),
                    status = SegmentStatus.PENDING
                )
            )
            val segmentDao = FakeSegmentDao(initialSegments)
            val segmented = SegmentedTransfer(
                client = client,
                activeCalls = registry,
                segmentDao = segmentDao,
                budget = budget,
                aggregator = aggregator,
                hostProfiles = hostProfiles,
                dispatchers = testDispatchers()
            )

            val stagingFile = tempFolder.newFile("seg_4mb_align.part")
            stagingFile.writeBytes(payload.copyOfRange(0, resumeOffset))

            val outcome = segmented.run(
                config = SegmentedTransfer.Config(
                    downloadId = 201L,
                    url = srv.url("/large-seg.bin"),
                    host = "127.0.0.1",
                    allowInsecureHttp = true,
                    ifRangeValidator = "\"align-seg\"",
                    expectedETag = "\"align-seg\"",
                    expectedLastModified = null,
                    totalBytes = totalSize.toLong(),
                    extraHeaders = emptyMap(),
                    desiredConnections = 1,
                    maxConnections = 1
                ),
                stagingFile = stagingFile,
                segments = initialSegments,
                rate = {},
                shouldContinue = { true }
            )

            assertEquals(SegmentedTransfer.Outcome.Completed, outcome)
            assertEquals(2, srv.requests.size)
            assertEquals("bytes=${resumeOffset - 4096}-${totalSize - 1}", srv.requests[0].header("Range"))
            assertEquals("bytes=$align-${totalSize - 1}", srv.requests[1].header("Range"))
            assertTrue(srv.requests[1].header("Connection").equals("close", ignoreCase = true))
            assertArrayEquals(payload, stagingFile.readBytes())

            val persisted = segmentDao.getForDownload(201L)
            assertEquals(1, persisted.size)
            assertEquals(SegmentStatus.DONE, persisted[0].status)
            assertEquals(totalSize.toLong(), persisted[0].currentByte)
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 5. SegmentWorker: staging_overlap_unreadable maps to ErrorClass.STORAGE
    // -------------------------------------------------------------------------

    @Test
    fun segmentWorker_unreadableStagingDuringOverlapVerify_failsWithStorageErrorClass() = runBlocking {
        val totalSize = 64 * 1024
        val payload = deterministicBytes(totalSize)
        val server = LocalHttpTestServer { req ->
            val (start, end) = parseRangeHeader(req.header("Range"), totalSize.toLong())
                ?: return@LocalHttpTestServer TestHttpResponse(code = 400)
            TestHttpResponse(
                code = 206,
                headers = mapOf("Content-Range" to "bytes $start-$end/$totalSize"),
                body = payload.copyOfRange(start.toInt(), end.toInt() + 1)
            )
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val worker = SegmentWorker(
                client = client,
                activeCalls = registry,
                config = SegmentWorker.Config(
                    downloadId = 202L,
                    url = srv.url("/unreadable.bin"),
                    allowInsecureHttp = true,
                    ifRangeValidator = null,
                    expectedETag = null,
                    expectedLastModified = null,
                    totalBytes = totalSize.toLong(),
                    extraHeaders = emptyMap()
                )
            )

            // Handle claims progress at 16KB, but local staging file is empty (0 bytes) and not preallocated.
            val emptyFile = tempFolder.newFile("seg_empty.part")
            val handle = SegmentHandle(
                rowId = 1L,
                index = 0,
                startByte = 0L,
                initialEndByte = totalSize - 1L,
                initialCurrentByte = 16 * 1024L
            )
            val outcome = PositionedStagingFile(emptyFile, preallocateTo = null).use { staging ->
                worker.run(
                    handle = handle,
                    file = staging,
                    rate = {},
                    shouldContinue = { true },
                    onProgress = {},
                    onWatchStart = {},
                    onWatchEnd = {}
                )
            }

            assertTrue("Expected Failed outcome, got $outcome", outcome is SegmentWorker.Outcome.Failed)
            val failed = outcome as SegmentWorker.Outcome.Failed
            assertEquals(ErrorClass.STORAGE, failed.error.errorClass)
            assertEquals("staging_overlap_unreadable", failed.error.code)
        }
    }

    // -------------------------------------------------------------------------
    // 6. SegmentedTransfer: 429 & 503 relinquish slot & releaseClaim without losing segment
    // -------------------------------------------------------------------------

    @Test
    fun segmentedTransfer_http429_relinquishesSlotReleasesClaimAndRemainingWorkerCompletesAll() = runBlocking {
        assertThrottleRelinquishAndComplete(throttleStatusCode = 429, downloadId = 203L, host = "throttle429.example.com")
    }

    @Test
    fun segmentedTransfer_http503_relinquishesSlotReleasesClaimAndRemainingWorkerCompletesAll() = runBlocking {
        assertThrottleRelinquishAndComplete(throttleStatusCode = 503, downloadId = 204L, host = "throttle503.example.com")
    }

    private suspend fun assertThrottleRelinquishAndComplete(
        throttleStatusCode: Int,
        downloadId: Long,
        host: String
    ) {
        val segSize = 64 * 1024
        val totalSize = segSize * 2
        val payload = deterministicBytes(totalSize)

        val seg0Started = CountDownLatch(1)
        val seg1ThrottledReturned = CountDownLatch(1)
        val seg1FirstHit = AtomicBoolean(false)
        val throttleHits = AtomicInteger(0)

        val server = LocalHttpTestServer { req ->
            val (start, end) = parseRangeHeader(req.header("Range"), totalSize.toLong())
                ?: return@LocalHttpTestServer TestHttpResponse(code = 400)
            if (start == segSize.toLong() && seg1FirstHit.compareAndSet(false, true)) {
                // Ensure segment 0 worker is active so held == 2 when segment 1 gets throttled.
                seg0Started.await(3, TimeUnit.SECONDS)
                throttleHits.incrementAndGet()
                seg1ThrottledReturned.countDown()
                return@LocalHttpTestServer TestHttpResponse(
                    code = throttleStatusCode,
                    closeConnection = true
                )
            }

            val slice = payload.copyOfRange(start.toInt(), end.toInt() + 1)
            if (start == 0L) {
                TestHttpResponse(
                    code = 206,
                    headers = mapOf("Content-Range" to "bytes $start-$end/$totalSize"),
                    overrideContentLength = slice.size.toLong(),
                    bodyWriter = { out ->
                        seg0Started.countDown()
                        val half = slice.size / 2
                        out.write(slice, 0, half)
                        out.flush()
                        seg1ThrottledReturned.await(3, TimeUnit.SECONDS)
                        // Give the throttled worker time to relinquish its slot and release segment 1's claim.
                        Thread.sleep(150L)
                        out.write(slice, half, slice.size - half)
                        out.flush()
                    }
                )
            } else {
                TestHttpResponse(
                    code = 206,
                    headers = mapOf("Content-Range" to "bytes $start-$end/$totalSize"),
                    body = slice
                )
            }
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val aggregator = ProgressAggregator(FakeCheckpointDao(), FakeAnalyticsDao(), testDispatchers())
            val hostProfiles = HostProfileCache()

            val initialSegments = listOf(
                DownloadSegmentEntity(
                    id = 1L,
                    downloadId = downloadId,
                    index = 0,
                    startByte = 0L,
                    endByte = segSize - 1L,
                    currentByte = 0L,
                    status = SegmentStatus.PENDING
                ),
                DownloadSegmentEntity(
                    id = 2L,
                    downloadId = downloadId,
                    index = 1,
                    startByte = segSize.toLong(),
                    endByte = totalSize - 1L,
                    currentByte = segSize.toLong(),
                    status = SegmentStatus.PENDING
                )
            )
            val segmentDao = FakeSegmentDao(initialSegments)
            val segmented = SegmentedTransfer(
                client = client,
                activeCalls = registry,
                segmentDao = segmentDao,
                budget = budget,
                aggregator = aggregator,
                hostProfiles = hostProfiles,
                dispatchers = testDispatchers()
            )
            val stagingFile = tempFolder.newFile("seg_throttle_$throttleStatusCode.part")

            val outcome = withTimeout(10_000L) {
                segmented.run(
                    config = SegmentedTransfer.Config(
                        downloadId = downloadId,
                        url = srv.url("/throttled.bin"),
                        host = host,
                        allowInsecureHttp = true,
                        ifRangeValidator = null,
                        expectedETag = null,
                        expectedLastModified = null,
                        totalBytes = totalSize.toLong(),
                        extraHeaders = emptyMap(),
                        desiredConnections = 2,
                        maxConnections = 2
                    ),
                    stagingFile = stagingFile,
                    segments = initialSegments,
                    rate = {},
                    shouldContinue = { true }
                )
            }

            assertEquals(SegmentedTransfer.Outcome.Completed, outcome)
            assertEquals(1, throttleHits.get())
            // Throttle at 2 connections reduces host cap down to 1.
            assertEquals(1, hostProfiles.autoConnectionCap(host))
            // Segment 1 had to be claimed again by the surviving worker after handle.releaseClaim().
            assertEquals(3, srv.requests.size)
            assertArrayEquals(payload, stagingFile.readBytes())
            assertTrue(segmentDao.getForDownload(downloadId).all { it.status == SegmentStatus.DONE })
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 7. SegmentedTransfer: Safe stop joins active workers before closing staging file
    // -------------------------------------------------------------------------

    @Test
    fun segmentedTransfer_safeStop_joinsWorkersBeforeClosingFileAndReleasesBudget() = runBlocking {
        val segSize = 128 * 1024
        val totalSize = segSize * 2
        val payload = deterministicBytes(totalSize)
        val bothStreaming = CountDownLatch(2)
        val continueFlag = AtomicBoolean(true)

        val server = LocalHttpTestServer { req ->
            val (start, end) = parseRangeHeader(req.header("Range"), totalSize.toLong())
                ?: return@LocalHttpTestServer TestHttpResponse(code = 400)
            val slice = payload.copyOfRange(start.toInt(), end.toInt() + 1)
            TestHttpResponse(
                code = 206,
                headers = mapOf("Content-Range" to "bytes $start-$end/$totalSize"),
                overrideContentLength = slice.size.toLong(),
                bodyWriter = { out ->
                    var offset = 0
                    val step = 4096
                    while (offset < slice.size) {
                        val len = minOf(step, slice.size - offset)
                        out.write(slice, offset, len)
                        out.flush()
                        if (offset == 0) {
                            bothStreaming.countDown()
                        }
                        offset += len
                        Thread.sleep(20L)
                    }
                }
            )
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val aggregator = ProgressAggregator(FakeCheckpointDao(), FakeAnalyticsDao(), testDispatchers())
            val hostProfiles = HostProfileCache()
            val initialSegments = listOf(
                DownloadSegmentEntity(1L, 205L, 0, 0L, segSize - 1L, 0L, SegmentStatus.PENDING),
                DownloadSegmentEntity(2L, 205L, 1, segSize.toLong(), totalSize - 1L, segSize.toLong(), SegmentStatus.PENDING)
            )
            val segmentDao = FakeSegmentDao(initialSegments)
            val segmented = SegmentedTransfer(
                client = client,
                activeCalls = registry,
                segmentDao = segmentDao,
                budget = budget,
                aggregator = aggregator,
                hostProfiles = hostProfiles,
                dispatchers = testDispatchers()
            )
            val stagingFile = tempFolder.newFile("seg_safe_stop.part")

            val runJob = async(Dispatchers.Default) {
                segmented.run(
                    config = SegmentedTransfer.Config(
                        downloadId = 205L,
                        url = srv.url("/slow-stop.bin"),
                        host = "127.0.0.1",
                        allowInsecureHttp = true,
                        ifRangeValidator = null,
                        expectedETag = null,
                        expectedLastModified = null,
                        totalBytes = totalSize.toLong(),
                        extraHeaders = emptyMap(),
                        desiredConnections = 2,
                        maxConnections = 2
                    ),
                    stagingFile = stagingFile,
                    segments = initialSegments,
                    rate = {},
                    shouldContinue = { continueFlag.get() }
                )
            }

            assertTrue("Both workers should start streaming", bothStreaming.await(5, TimeUnit.SECONDS))
            delay(80L)
            continueFlag.set(false)

            val outcome = withTimeout(5_000L) { runJob.await() }
            assertEquals(SegmentedTransfer.Outcome.Stopped, outcome)
            assertEquals(0, budget.inUse)
            assertEquals(0, budget.heldFor(205L))
        }
    }

    // -------------------------------------------------------------------------
    // 8. SegmentedTransfer / SegmentWorker: Keep-Alive preserved on reachedEnd
    // -------------------------------------------------------------------------

    @Test
    fun segmentedTransfer_reachedEnd_preservesKeepAliveAndReusesSingleTcpSocketAcrossSegments() = runBlocking {
        val segSize = 64 * 1024
        val totalSize = segSize * 2
        val payload = deterministicBytes(totalSize)

        val server = LocalHttpTestServer { req ->
            val (start, end) = parseRangeHeader(req.header("Range"), totalSize.toLong())
                ?: return@LocalHttpTestServer TestHttpResponse(code = 400)
            TestHttpResponse(
                code = 206,
                headers = mapOf(
                    "Content-Range" to "bytes $start-$end/$totalSize",
                    "ETag" to "\"keepalive-v1\""
                ),
                body = payload.copyOfRange(start.toInt(), end.toInt() + 1),
                closeConnection = false
            )
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val aggregator = ProgressAggregator(FakeCheckpointDao(), FakeAnalyticsDao(), testDispatchers())
            val hostProfiles = HostProfileCache()

            val initialSegments = listOf(
                DownloadSegmentEntity(1L, 206L, 0, 0L, segSize - 1L, 0L, SegmentStatus.PENDING),
                DownloadSegmentEntity(2L, 206L, 1, segSize.toLong(), totalSize - 1L, segSize.toLong(), SegmentStatus.PENDING)
            )
            val segmentDao = FakeSegmentDao(initialSegments)
            val segmented = SegmentedTransfer(
                client = client,
                activeCalls = registry,
                segmentDao = segmentDao,
                budget = budget,
                aggregator = aggregator,
                hostProfiles = hostProfiles,
                dispatchers = testDispatchers()
            )
            val stagingFile = tempFolder.newFile("seg_keepalive.part")

            val outcome = segmented.run(
                config = SegmentedTransfer.Config(
                    downloadId = 206L,
                    url = srv.url("/keepalive.bin"),
                    host = "127.0.0.1",
                    allowInsecureHttp = true,
                    ifRangeValidator = "\"keepalive-v1\"",
                    expectedETag = "\"keepalive-v1\"",
                    expectedLastModified = null,
                    totalBytes = totalSize.toLong(),
                    extraHeaders = emptyMap(),
                    desiredConnections = 1,
                    maxConnections = 1
                ),
                stagingFile = stagingFile,
                segments = initialSegments,
                rate = {},
                shouldContinue = { true }
            )

            assertEquals(SegmentedTransfer.Outcome.Completed, outcome)
            assertEquals(2, srv.requests.size)
            assertEquals(
                "Expected Keep-Alive reuse of a single TCP socket across both segments",
                1,
                srv.acceptedConnections
            )
            assertEquals(srv.requests[0].connectionId, srv.requests[1].connectionId)
            assertEquals(1, srv.requests[0].requestIndexOnConnection)
            assertEquals(2, srv.requests[1].requestIndexOnConnection)
            assertArrayEquals(payload, stagingFile.readBytes())
            assertEquals(0, budget.inUse)
        }
    }
}