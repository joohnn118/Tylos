package com.udm

import com.udm.common.ErrorClass
import com.udm.download.ActiveTransferRegistry
import com.udm.download.ConnectionBudget
import com.udm.download.HlsPlaylist
import com.udm.download.HlsPlaylistParser
import com.udm.download.HlsTransfer
import com.udm.download.TransferOutcome
import com.udm.network.HttpPolicyInterceptor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsTransferRegressionTest {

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

    private fun deterministicBytes(size: Int, seed: Int = 0x37): ByteArray = ByteArray(size) { i ->
        ((i * 29 + seed) xor (i ushr 7)).toByte()
    }

    private fun encryptAes128Cbc(plain: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    // -------------------------------------------------------------------------
    // 1. HlsPlaylistParser: isHlsUrl, master sorting, invalid BYTERANGE, first EXT-X-MAP
    // -------------------------------------------------------------------------

    @Test
    fun hlsPlaylistParser_detectsHlsUrlsAndSortsMasterVariants() {
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/live/master.m3u8"))
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/stream.m3u8?token=abc"))
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/play?format=m3u8&id=1"))
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/video", "application/vnd.apple.mpegurl; charset=utf-8"))
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/video", "application/x-mpegurl"))
        assertFalse(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/movie.mp4", "video/mp4"))
        assertFalse(HlsPlaylistParser.isHlsUrl("", null))

        val masterText = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            low/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,AVERAGE-BANDWIDTH=2200000,RESOLUTION=1920x1080
            fullhd/high.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080
            fullhd/ultra.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            hd/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=9999999,RESOLUTION=1920x1080
            fullhd/ultra.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse("https://cdn.example.com/streams/master.m3u8", masterText)
        assertTrue(parsed is HlsPlaylist.Master)
        val variants = (parsed as HlsPlaylist.Master).variants
        // Duplicate URL removed; sorted by height desc, then bandwidth desc.
        assertEquals(4, variants.size)
        assertEquals("https://cdn.example.com/streams/fullhd/ultra.m3u8", variants[0].url)
        assertEquals(1080, variants[0].height)
        assertEquals(4_000_000L, variants[0].bandwidth)
        assertEquals("https://cdn.example.com/streams/fullhd/high.m3u8", variants[1].url)
        assertEquals(2_200_000L, variants[1].effectiveBandwidth)
        assertEquals("https://cdn.example.com/streams/hd/index.m3u8", variants[2].url)
        assertEquals("https://cdn.example.com/streams/low/index.m3u8", variants[3].url)
    }

    @Test
    fun hlsPlaylistParser_filtersInvalidByteRangesAndPreservesFirstInitMap() {
        val mediaText = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init_first.mp4",BYTERANGE="512@0"
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:100@512
            media.mp4
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:50
            media.mp4
            #EXT-X-MAP:URI="init_second_should_be_ignored.mp4",BYTERANGE="256@0"
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:0@662
            bad_zero.mp4
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:100@-5
            bad_neg_offset.mp4
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:100@notanumber
            bad_nan_offset.mp4
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse("https://cdn.example.com/vod/index.m3u8", mediaText)
        assertTrue(parsed is HlsPlaylist.Media)
        val media = parsed as HlsPlaylist.Media

        assertFalse(media.isLive)
        // First #EXT-X-MAP must be preserved, second ignored.
        assertEquals("https://cdn.example.com/vod/init_first.mp4", media.initMapUrl)
        assertEquals(0L, media.initMapByteRangeStart)
        assertEquals(512L, media.initMapByteRangeLength)

        assertEquals(5, media.segments.size)
        // Seg 0: explicit 100@512
        assertEquals(512L, media.segments[0].byteRangeStart)
        assertEquals(100L, media.segments[0].byteRangeLength)
        assertEquals(10L, media.segments[0].mediaSequence)
        // Seg 1: chained implicit offset -> start = 612, len = 50
        assertEquals(612L, media.segments[1].byteRangeStart)
        assertEquals(50L, media.segments[1].byteRangeLength)
        // Seg 2, 3, 4: invalid BYTERANGE values filtered to null
        for (idx in 2..4) {
            assertNull("Segment $idx start should be null", media.segments[idx].byteRangeStart)
            assertNull("Segment $idx length should be null", media.segments[idx].byteRangeLength)
        }
    }

    // -------------------------------------------------------------------------
    // 2. HlsTransfer: BYTERANGE 206 with wildcard /* and rejecting invalid 200 OK
    // -------------------------------------------------------------------------

    @Test
    fun hlsTransfer_byteRange_accepts206WithWildcardTotalAndRejectsInvalid200() = runBlocking {
        val fullMedia = deterministicBytes(8192, seed = 0x11)
        val seg0Slice = fullMedia.copyOfRange(0, 2048)
        val seg1Slice = fullMedia.copyOfRange(2048, 4096)

        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:2048@0
            media.ts
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:2048@2048
            media.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        // Case A: 206 with Content-Range: bytes start-end/* succeeds and sends Accept-Encoding: identity.
        val goodServer = LocalHttpTestServer { req ->
            when (req.target) {
                "/index.m3u8" -> TestHttpResponse(code = 200, body = playlist.toByteArray())
                "/media.ts" -> when (req.header("Range")) {
                    "bytes=0-2047" -> TestHttpResponse(
                        code = 206,
                        headers = mapOf("Content-Range" to "bytes 0-2047/*"),
                        body = seg0Slice
                    )
                    "bytes=2048-4095" -> TestHttpResponse(
                        code = 206,
                        headers = mapOf("Content-Range" to "bytes 2048-4095/*"),
                        body = seg1Slice
                    )
                    else -> TestHttpResponse(code = 400)
                }
                else -> TestHttpResponse(code = 404)
            }
        }

        goodServer.use { srv ->
            val client = buildTestClient()
            val budget = ConnectionBudget()
            val hls = HlsTransfer(client, ActiveTransferRegistry(), budget)
            val stagingFile = tempFolder.newFile("hls_br_good.part")
            val exactFinalSize = AtomicLong(-1L)

            val outcome = withTimeout(10_000L) {
                hls.run(
                    config = HlsTransfer.Config(
                        downloadId = 301L,
                        url = srv.url("/index.m3u8"),
                        initialFileName = "video.m3u8",
                        allowInsecureHttp = true,
                        extraHeaders = emptyMap()
                    ),
                    stagingFile = stagingFile,
                    acquireRate = {},
                    shouldContinue = { true },
                    onMetadataResolved = {},
                    onProgress = { _, _ -> },
                    onCompletedExactSize = { exactFinalSize.set(it) }
                )
            }

            assertEquals(TransferOutcome.Completed, outcome)
            assertEquals(4096L, exactFinalSize.get())
            assertArrayEquals(seg0Slice + seg1Slice, stagingFile.readBytes())
            val mediaRequests = srv.requests.filter { it.target == "/media.ts" }
            assertEquals(2, mediaRequests.size)
            assertTrue(mediaRequests.all { it.header("Accept-Encoding").equals("identity", ignoreCase = true) })
            assertEquals(0, budget.inUse)
        }

        // Case B: Server ignores Range and returns 200 OK with full body -> MUST fail with hls_byterange_mismatch.
        val bad200Server = LocalHttpTestServer { req ->
            when (req.target) {
                "/index.m3u8" -> TestHttpResponse(code = 200, body = playlist.toByteArray())
                "/media.ts" -> TestHttpResponse(code = 200, body = fullMedia)
                else -> TestHttpResponse(code = 404)
            }
        }

        bad200Server.use { srv ->
            val client = buildTestClient()
            val budget = ConnectionBudget()
            val hls = HlsTransfer(client, ActiveTransferRegistry(), budget)
            val stagingFile = tempFolder.newFile("hls_br_bad200.part")

            val outcome = withTimeout(10_000L) {
                hls.run(
                    config = HlsTransfer.Config(
                        downloadId = 302L,
                        url = srv.url("/index.m3u8"),
                        initialFileName = "video.m3u8",
                        allowInsecureHttp = true,
                        extraHeaders = emptyMap()
                    ),
                    stagingFile = stagingFile,
                    acquireRate = {},
                    shouldContinue = { true },
                    onMetadataResolved = {},
                    onProgress = { _, _ -> },
                    onCompletedExactSize = {}
                )
            }

            assertTrue("Expected Failed outcome, got $outcome", outcome is TransferOutcome.Failed)
            val err = (outcome as TransferOutcome.Failed).error
            assertEquals(ErrorClass.PERMANENT, err.errorClass)
            assertEquals("hls_byterange_mismatch", err.code)
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 3. HlsTransfer: AES-128 decryption with short hex IV, non-16B key rejection, non-hex IV rejection
    // -------------------------------------------------------------------------

    @Test
    fun hlsTransfer_aes128_acceptsShortZeroPaddedHexIvAndRejectsInvalidKeyAndNonHexIv() = runBlocking {
        val validKey = ByteArray(16) { (0x10 + it).toByte() }
        // Short hex IV "0x1a2b" left-padded with zeros to 16 bytes -> 14 zero bytes + 0x1A, 0x2B.
        val expectedIv = ByteArray(16).apply {
            this[14] = 0x1A.toByte()
            this[15] = 0x2B.toByte()
        }
        val plainSeg = deterministicBytes(4096, seed = 0x55)
        val cipherSeg = encryptAes128Cbc(plainSeg, validKey, expectedIv)

        val server = LocalHttpTestServer { req ->
            when (req.target) {
                "/ok.m3u8" -> TestHttpResponse(
                    code = 200,
                    body = """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-KEY:METHOD=AES-128,URI="key_ok.bin",IV=0x1a2b
                        #EXTINF:4.0,
                        seg.enc
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                )
                "/badkey_short.m3u8" -> TestHttpResponse(
                    code = 200,
                    body = """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-KEY:METHOD=AES-128,URI="key_15b.bin",IV=0x1a2b
                        #EXTINF:4.0,
                        seg.enc
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                )
                "/badkey_long.m3u8" -> TestHttpResponse(
                    code = 200,
                    body = """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-KEY:METHOD=AES-128,URI="key_17b.bin",IV=0x1a2b
                        #EXTINF:4.0,
                        seg.enc
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                )
                "/badiv.m3u8" -> TestHttpResponse(
                    code = 200,
                    body = """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-KEY:METHOD=AES-128,URI="key_ok.bin",IV=0xZZZZ
                        #EXTINF:4.0,
                        seg.enc
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                )
                "/key_ok.bin" -> TestHttpResponse(code = 200, body = validKey)
                "/key_15b.bin" -> TestHttpResponse(code = 200, body = ByteArray(15) { 1 })
                "/key_17b.bin" -> TestHttpResponse(code = 200, body = ByteArray(17) { 2 })
                "/seg.enc" -> TestHttpResponse(code = 200, body = cipherSeg)
                else -> TestHttpResponse(code = 404)
            }
        }

        server.use { srv ->
            val client = buildTestClient()
            val budget = ConnectionBudget()
            val hls = HlsTransfer(client, ActiveTransferRegistry(), budget)

            // A: Short hex IV succeeds and decrypts byte-for-byte.
            val okFile = tempFolder.newFile("hls_aes_ok.part")
            val okOutcome = hls.run(
                config = HlsTransfer.Config(303L, srv.url("/ok.m3u8"), "enc.m3u8", true, emptyMap()),
                stagingFile = okFile,
                acquireRate = {},
                shouldContinue = { true },
                onMetadataResolved = {},
                onProgress = { _, _ -> },
                onCompletedExactSize = {}
            )
            assertEquals(TransferOutcome.Completed, okOutcome)
            assertArrayEquals(plainSeg, okFile.readBytes())

            // B: 15-byte key rejected as PERMANENT hls_invalid_key.
            val shortKeyOutcome = hls.run(
                config = HlsTransfer.Config(304L, srv.url("/badkey_short.m3u8"), "enc.m3u8", true, emptyMap()),
                stagingFile = tempFolder.newFile("hls_aes_15b.part"),
                acquireRate = {},
                shouldContinue = { true },
                onMetadataResolved = {},
                onProgress = { _, _ -> },
                onCompletedExactSize = {}
            )
            assertTrue(shortKeyOutcome is TransferOutcome.Failed)
            assertEquals(ErrorClass.PERMANENT, (shortKeyOutcome as TransferOutcome.Failed).error.errorClass)
            assertEquals("hls_invalid_key", shortKeyOutcome.error.code)

            // C: 17-byte key rejected as PERMANENT hls_invalid_key.
            val longKeyOutcome = hls.run(
                config = HlsTransfer.Config(305L, srv.url("/badkey_long.m3u8"), "enc.m3u8", true, emptyMap()),
                stagingFile = tempFolder.newFile("hls_aes_17b.part"),
                acquireRate = {},
                shouldContinue = { true },
                onMetadataResolved = {},
                onProgress = { _, _ -> },
                onCompletedExactSize = {}
            )
            assertTrue(longKeyOutcome is TransferOutcome.Failed)
            assertEquals(ErrorClass.PERMANENT, (longKeyOutcome as TransferOutcome.Failed).error.errorClass)
            assertEquals("hls_invalid_key", longKeyOutcome.error.code)

            // D: Non-hex IV rejected as PERMANENT hls_decrypt_failed.
            val badIvOutcome = hls.run(
                config = HlsTransfer.Config(306L, srv.url("/badiv.m3u8"), "enc.m3u8", true, emptyMap()),
                stagingFile = tempFolder.newFile("hls_aes_badiv.part"),
                acquireRate = {},
                shouldContinue = { true },
                onMetadataResolved = {},
                onProgress = { _, _ -> },
                onCompletedExactSize = {}
            )
            assertTrue(badIvOutcome is TransferOutcome.Failed)
            assertEquals(ErrorClass.PERMANENT, (badIvOutcome as TransferOutcome.Failed).error.errorClass)
            assertEquals("hls_decrypt_failed", badIvOutcome.error.code)
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 4. HlsTransfer: No Authorization / Cookie / Referer leak across origins & shared cloud domains
    // -------------------------------------------------------------------------

    @Test
    fun hlsTransfer_headersForTarget_doesNotLeakAuthOrCookieToThirdPartyOrSharedCloudOrDowngrade() = runBlocking {
        val segBytes = deterministicBytes(1024, seed = 0x77)

        // Part A: Real local HTTP servers on two distinct origins (port A -> port B).
        val thirdPartyServer = LocalHttpTestServer {
            TestHttpResponse(code = 200, body = segBytes)
        }
        thirdPartyServer.use { thirdParty ->
            val originServer = LocalHttpTestServer { req ->
                if (req.target == "/list.m3u8") {
                    TestHttpResponse(
                        code = 200,
                        body = """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:4
                            #EXTINF:4.0,
                            ${thirdParty.url("/remote_seg.ts")}
                            #EXT-X-ENDLIST
                        """.trimIndent().toByteArray()
                    )
                } else {
                    TestHttpResponse(code = 404)
                }
            }
            originServer.use { origin ->
                val budget = ConnectionBudget()
                val hls = HlsTransfer(buildTestClient(), ActiveTransferRegistry(), budget)
                val outcome = hls.run(
                    config = HlsTransfer.Config(
                        downloadId = 307L,
                        url = origin.url("/list.m3u8"),
                        initialFileName = "stream.m3u8",
                        allowInsecureHttp = true,
                        extraHeaders = mapOf(
                            "Authorization" to "Bearer top-secret",
                            "Proxy-Authorization" to "Basic cHJveHk6cGFzcw==",
                            "Cookie" to "session=xyz",
                            "User-Agent" to "TylosHlsTest/1.0"
                        )
                    ),
                    stagingFile = tempFolder.newFile("hls_cross_port.part"),
                    acquireRate = {},
                    shouldContinue = { true },
                    onMetadataResolved = {},
                    onProgress = { _, _ -> },
                    onCompletedExactSize = {}
                )

                assertEquals(TransferOutcome.Completed, outcome)
                // Origin playlist request gets full headers (same origin).
                assertEquals("Bearer top-secret", origin.requests[0].header("Authorization"))
                assertEquals("session=xyz", origin.requests[0].header("Cookie"))
                // Third-party segment request MUST NOT receive Authorization, Proxy-Authorization, or Cookie.
                assertEquals(1, thirdParty.requests.size)
                assertNull(thirdParty.requests[0].header("Authorization"))
                assertNull(thirdParty.requests[0].header("Proxy-Authorization"))
                assertNull(thirdParty.requests[0].header("Cookie"))
                assertEquals("TylosHlsTest/1.0", thirdParty.requests[0].header("User-Agent"))
                assertEquals(0, budget.inUse)
            }
        }

        // Part B: HTTPS subdomain cookie preservation vs shared cloud isolation vs HTTPS->HTTP Referer downgrade.
        val capturedByUrl = ConcurrentHashMap<String, Request>()
        val mockHttpsClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val urlStr = req.url.toString()
                capturedByUrl[urlStr] = req
                val bodyBytes = when (urlStr) {
                    "https://www.example.com/list.m3u8" -> """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXTINF:4.0,
                        https://cdn.example.com/seg_sub.ts
                        #EXTINF:4.0,
                        https://evil.other.org/seg_third.ts
                        #EXTINF:4.0,
                        http://www.example.com/seg_downgrade.ts
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                    "https://tenant-a.s3.amazonaws.com/list.m3u8" -> """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXTINF:4.0,
                        https://tenant-b.s3.amazonaws.com/seg_cloud.ts
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                    else -> segBytes
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyBytes.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

        val budget = ConnectionBudget()
        val hls = HlsTransfer(mockHttpsClient, ActiveTransferRegistry(), budget)
        val sensitiveHeaders = mapOf(
            "Authorization" to "Bearer secret",
            "Proxy-Authorization" to "Basic abc",
            "Cookie" to "sid=12345",
            "Referer" to "https://www.example.com/player",
            "User-Agent" to "TylosHlsTest/1.0"
        )

        assertEquals(
            TransferOutcome.Completed,
            hls.run(
                config = HlsTransfer.Config(308L, "https://www.example.com/list.m3u8", "a.m3u8", true, sensitiveHeaders),
                stagingFile = tempFolder.newFile("hls_https_rules.part"),
                acquireRate = {},
                shouldContinue = { true },
                onMetadataResolved = {},
                onProgress = { _, _ -> },
                onCompletedExactSize = {},
                clientOverride = mockHttpsClient
            )
        )

        val subReq = capturedByUrl["https://cdn.example.com/seg_sub.ts"]
        assertNotNull(subReq)
        assertNull(subReq!!.header("Authorization"))
        assertNull(subReq.header("Proxy-Authorization"))
        assertEquals("sid=12345", subReq.header("Cookie"))
        assertEquals("https://www.example.com/player", subReq.header("Referer"))

        val thirdReq = capturedByUrl["https://evil.other.org/seg_third.ts"]
        assertNotNull(thirdReq)
        assertNull(thirdReq!!.header("Authorization"))
        assertNull(thirdReq.header("Cookie"))

        val downgradeReq = capturedByUrl["http://www.example.com/seg_downgrade.ts"]
        assertNotNull(downgradeReq)
        assertNull(downgradeReq!!.header("Authorization"))
        assertNull(downgradeReq.header("Cookie"))
        assertNull(downgradeReq.header("Referer"))

        assertEquals(
            TransferOutcome.Completed,
            hls.run(
                config = HlsTransfer.Config(309L, "https://tenant-a.s3.amazonaws.com/list.m3u8", "b.m3u8", true, sensitiveHeaders),
                stagingFile = tempFolder.newFile("hls_cloud_rules.part"),
                acquireRate = {},
                shouldContinue = { true },
                onMetadataResolved = {},
                onProgress = { _, _ -> },
                onCompletedExactSize = {},
                clientOverride = mockHttpsClient
            )
        )

        val cloudReq = capturedByUrl["https://tenant-b.s3.amazonaws.com/seg_cloud.ts"]
        assertNotNull(cloudReq)
        assertNull(cloudReq!!.header("Authorization"))
        assertNull(cloudReq.header("Proxy-Authorization"))
        assertNull(cloudReq.header("Cookie"))
        assertEquals(0, budget.inUse)
    }

    // -------------------------------------------------------------------------
    // 5. HlsTransfer: Resume preserves committedBytes and truncates partial mid-segment write
    // -------------------------------------------------------------------------

    @Test
    fun hlsTransfer_pauseMidSegmentAppend_truncatesToCommittedBytesAndResumesCleanly() = runBlocking {
        // 128KB per segment ensures appendFileToStaging writes in two 64KB chunks.
        val seg0 = deterministicBytes(128 * 1024, seed = 1)
        val seg1 = deterministicBytes(128 * 1024, seed = 2)
        val seg2 = deterministicBytes(128 * 1024, seed = 3)
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            seg0.ts
            #EXTINF:4.0,
            seg1.ts
            #EXTINF:4.0,
            seg2.ts
            #EXT-X-ENDLIST
        """.trimIndent().toByteArray()

        val server = LocalHttpTestServer { req ->
            when (req.target) {
                "/index.m3u8" -> TestHttpResponse(code = 200, body = playlist)
                "/seg0.ts" -> TestHttpResponse(code = 200, body = seg0)
                "/seg1.ts" -> TestHttpResponse(code = 200, body = seg1)
                "/seg2.ts" -> TestHttpResponse(code = 200, body = seg2)
                else -> TestHttpResponse(code = 404)
            }
        }

        server.use { srv ->
            val client = buildTestClient()
            val budget = ConnectionBudget()
            val hls = HlsTransfer(client, ActiveTransferRegistry(), budget)
            val stagingFile = tempFolder.newFile("hls_resume_mid.part")

            // Run 1: pause right after the first 64KB chunk of seg1 is written (mid-segment).
            val keepGoing = AtomicBoolean(true)
            val triggeredMidSeg1Pause = AtomicBoolean(false)
            val run1Outcome = withTimeout(10_000L) {
                hls.run(
                    config = HlsTransfer.Config(310L, srv.url("/index.m3u8"), "clip.m3u8", true, emptyMap()),
                    stagingFile = stagingFile,
                    acquireRate = {},
                    shouldContinue = { keepGoing.get() },
                    onMetadataResolved = {},
                    onProgress = { written, estimatedTotal ->
                        if (written > seg0.size.toLong() && estimatedTotal == null) {
                            triggeredMidSeg1Pause.set(true)
                            keepGoing.set(false)
                        }
                    },
                    onCompletedExactSize = {}
                )
            }

            assertTrue("Expected pause to trigger mid-segment 1", triggeredMidSeg1Pause.get())
            assertEquals(TransferOutcome.Paused, run1Outcome)
            // Partial write of seg1 MUST have been truncated back to seg0.size (committedBytes).
            assertEquals(seg0.size.toLong(), stagingFile.length())
            assertArrayEquals(seg0, stagingFile.readBytes())

            val stateFile = hls.stateFileFor(stagingFile)
            assertTrue("Resume state file should exist after pause", stateFile.exists())
            val stateLines = stateFile.readLines()
            assertEquals("1", stateLines[1].trim())
            assertEquals(seg0.size.toString(), stateLines[2].trim())
            assertEquals(0, budget.inUse)

            // Run 2: resume from state -> seg0 must NOT be requested again, final output exact.
            srv.requests.clear()
            val exactCompletedSize = AtomicLong(-1L)
            val run2Outcome = withTimeout(10_000L) {
                hls.run(
                    config = HlsTransfer.Config(310L, srv.url("/index.m3u8"), "clip.m3u8", true, emptyMap()),
                    stagingFile = stagingFile,
                    acquireRate = {},
                    shouldContinue = { true },
                    onMetadataResolved = {},
                    onProgress = { _, _ -> },
                    onCompletedExactSize = { exactCompletedSize.set(it) }
                )
            }

            assertEquals(TransferOutcome.Completed, run2Outcome)
            val run2Targets = srv.requests.map { it.target }
            assertFalse("Segment 0 must not be re-downloaded on resume", "/seg0.ts" in run2Targets)
            assertTrue("/seg1.ts" in run2Targets)
            assertTrue("/seg2.ts" in run2Targets)
            assertEquals((seg0.size + seg1.size + seg2.size).toLong(), exactCompletedSize.get())
            assertArrayEquals(seg0 + seg1 + seg2, stagingFile.readBytes())
            assertFalse("Resume state file should be cleaned up on completion", stateFile.exists())
            assertEquals(0, budget.inUse)
        }
    }

    // -------------------------------------------------------------------------
    // 6. HlsTransfer: ENOSPC ("No space left on device") maps to ErrorClass.STORAGE
    // -------------------------------------------------------------------------

    @Test
    fun hlsTransfer_noSpaceIoException_failsImmediatelyWithStorageErrorClass() = runBlocking {
        val segRequests = AtomicInteger(0)
        val noSpaceClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/index.m3u8") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                                #EXTM3U
                                #EXT-X-TARGETDURATION:4
                                #EXTINF:4.0,
                                seg0.ts
                                #EXT-X-ENDLIST
                            """.trimIndent().toResponseBody("application/vnd.apple.mpegurl".toMediaType())
                        )
                        .build()
                } else {
                    segRequests.incrementAndGet()
                    throw IOException("No space left on device")
                }
            }
            .build()

        val budget = ConnectionBudget()
        val hls = HlsTransfer(noSpaceClient, ActiveTransferRegistry(), budget)
        val outcome = hls.run(
            config = HlsTransfer.Config(311L, "https://cdn.example.com/index.m3u8", "disk.m3u8", true, emptyMap()),
            stagingFile = tempFolder.newFile("hls_nospace.part"),
            acquireRate = {},
            shouldContinue = { true },
            onMetadataResolved = {},
            onProgress = { _, _ -> },
            onCompletedExactSize = {},
            clientOverride = noSpaceClient
        )

        assertTrue("Expected Failed outcome, got $outcome", outcome is TransferOutcome.Failed)
        val err = (outcome as TransferOutcome.Failed).error
        assertEquals(ErrorClass.STORAGE, err.errorClass)
        assertEquals("hls_no_space", err.code)
        // Must fail immediately without retrying a storage exhaustion error.
        assertEquals(1, segRequests.get())
        assertEquals(0, budget.inUse)
    }

    // -------------------------------------------------------------------------
    // 7. HlsTransfer: Releases only its own ConnectionBudget slots & preserves other lease calls/temp dir
    // -------------------------------------------------------------------------

    @Test
    fun hlsTransfer_releasesOnlyOwnBudgetSlotsAndDoesNotCancelOtherLeaseCallsOrDeleteSiblingTempDir() = runBlocking {
        val segBytes = deterministicBytes(8192, seed = 0x22)
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            seg0.ts
            #EXTINF:4.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent().toByteArray()

        val server = LocalHttpTestServer { req ->
            when (req.target) {
                "/index.m3u8" -> TestHttpResponse(code = 200, body = playlist)
                "/seg0.ts", "/seg1.ts" -> TestHttpResponse(code = 200, body = segBytes)
                else -> TestHttpResponse(code = 404)
            }
        }

        server.use { srv ->
            val client = buildTestClient()
            val registry = ActiveTransferRegistry()
            val budget = ConnectionBudget()
            val hls = HlsTransfer(client, registry, budget)
            val stagingFile = tempFolder.newFile("hls_lease_iso.part")

            // Simulate another active run's sibling workspace inside tempDir.
            val siblingRunDir = File(hls.tempDirFor(stagingFile), "run_other_lease").apply { mkdirs() }
            val siblingMarker = File(siblingRunDir, "active.tmp").apply { writeText("keep") }

            // Simulate another lease's registered call on the same downloadId.
            val otherLeaseCall = client.newCall(Request.Builder().url(srv.url("/other")).build())
            registry.beginLease(312L, "other-lease")
            registry.register(312L, otherLeaseCall)

            val otherLeaseSlotsAcquired = AtomicBoolean(false)
            val keepGoing = AtomicBoolean(true)

            val outcome = withTimeout(10_000L) {
                hls.run(
                    config = HlsTransfer.Config(312L, srv.url("/index.m3u8"), "iso.m3u8", true, emptyMap()),
                    stagingFile = stagingFile,
                    acquireRate = {},
                    shouldContinue = { keepGoing.get() },
                    onMetadataResolved = {
                        // Once HlsTransfer has acquired its own base slot, simulate another lease
                        // holding 2 extra slots on the same downloadId before this run pauses.
                        if (otherLeaseSlotsAcquired.compareAndSet(false, true)) {
                            assertTrue(budget.tryAcquireExtra(312L, maxForTransfer = 16))
                            assertTrue(budget.tryAcquireExtra(312L, maxForTransfer = 16))
                            keepGoing.set(false)
                        }
                    },
                    onProgress = { _, _ -> },
                    onCompletedExactSize = {}
                )
            }

            assertEquals(TransferOutcome.Paused, outcome)
            assertTrue(otherLeaseSlotsAcquired.get())
            // HlsTransfer must release ONLY its own slots (1), leaving the other lease's 2 slots intact.
            assertEquals(2, budget.heldFor(312L))
            assertEquals(2, budget.inUse)
            // HlsTransfer must cancel only runCalls, never the other lease's call in ActiveTransferRegistry.
            assertFalse("Other lease's call must remain uncancelled", otherLeaseCall.isCanceled())
            // Non-recursive tempDir.delete() must preserve sibling run directory.
            assertTrue("Sibling run file must survive non-recursive cleanup", siblingMarker.exists())

            budget.releaseAll(312L)
            assertEquals(0, budget.inUse)
        }
    }
}