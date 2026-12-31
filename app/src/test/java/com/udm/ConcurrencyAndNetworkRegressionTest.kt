package com.udm

import com.udm.common.NetworkType
import com.udm.common.PerLinkProxyMode
import com.udm.data.TransientSecretStore
import com.udm.download.ActiveTransferRegistry
import com.udm.download.ProgressAggregator
import com.udm.download.TokenBucket
import com.udm.network.AllowHttpTag
import com.udm.network.CleartextPolicyException
import com.udm.network.HostProfileCache
import com.udm.network.HttpPolicyInterceptor
import com.udm.network.NativeProxyController
import com.udm.network.OriginScope
import com.udm.network.PerLinkProxyConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.Authenticator as JvmAuthenticator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ConcurrencyAndNetworkRegressionTest {

    @After
    fun tearDown() {
        JvmAuthenticator.setDefault(null)
    }

    // -------------------------------------------------------------------------
    // 1. ActiveTransferRegistry: Lease isolation
    // -------------------------------------------------------------------------

    @Test
    fun activeTransferRegistry_cancelForLease_cancelsOnlyTargetLeaseAndPreservesActiveLease() {
        val registry = ActiveTransferRegistry()
        val client = OkHttpClient()
        val req = Request.Builder().url("https://example.com/file.bin").build()

        val lease1CallA = client.newCall(req)
        val lease1CallB = client.newCall(req)
        val lease2Call = client.newCall(req)

        registry.beginLease(10L, "lease-1")
        assertEquals("lease-1", registry.currentLease(10L))
        registry.register(10L, lease1CallA)
        registry.register(10L, lease1CallB)

        // New lease takes over before stale lease finishes cleanup.
        registry.beginLease(10L, "lease-2")
        assertEquals("lease-2", registry.currentLease(10L))
        registry.register(10L, lease2Call)

        // Stale lease ending must NOT clear the active new lease.
        registry.endLease(10L, "lease-1")
        assertEquals("lease-2", registry.currentLease(10L))

        // Cancelling the stale lease must only cancel calls tagged with lease-1.
        registry.cancelForLease(10L, "lease-1")
        assertTrue(lease1CallA.isCanceled())
        assertTrue(lease1CallB.isCanceled())
        assertFalse(lease2Call.isCanceled())

        // Cancelling lease-2 cancels only lease-2's call and ending lease-2 clears currentLease.
        registry.cancelForLease(10L, "lease-2")
        assertTrue(lease2Call.isCanceled())
        registry.endLease(10L, "lease-2")
        assertNull(registry.currentLease(10L))
    }

    // -------------------------------------------------------------------------
    // 2. TokenBucket: No starvation under low rate & concurrent workers
    // -------------------------------------------------------------------------

    @Test
    fun tokenBucket_requestExceedingOneSecondRate_completesWithoutStarvation() = runBlocking {
        val bucket = TokenBucket(bytesPerSecond = 20_000L)
        val startNs = System.nanoTime()
        withTimeout(5_000L) {
            // Requesting 30KB (> 20KB/s single-second bucket capacity) must succeed incrementally.
            bucket.acquire(30_000)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Expected rate limiting to take at least 900ms, got ${elapsedMs}ms", elapsedMs >= 900L)
    }

    @Test
    fun tokenBucket_concurrentWorkersAtLowSpeed_allProgressWithoutStarvation() = runBlocking {
        val bucket = TokenBucket(bytesPerSecond = 16_000L)
        val perWorkerCompleted = Array(4) { AtomicInteger(0) }

        val startNs = System.nanoTime()
        withTimeout(6_000L) {
            val jobs = (0 until 4).map { workerIdx ->
                async(Dispatchers.Default) {
                    val chunkSize = if (workerIdx % 2 == 0) 512 else 1_536
                    repeat(4) {
                        bucket.acquire(chunkSize)
                        perWorkerCompleted[workerIdx].addAndGet(chunkSize)
                    }
                }
            }
            jobs.awaitAll()
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertEquals(2_048, perWorkerCompleted[0].get())
        assertEquals(6_144, perWorkerCompleted[1].get())
        assertEquals(2_048, perWorkerCompleted[2].get())
        assertEquals(6_144, perWorkerCompleted[3].get())
        assertTrue("Total 16KB at 16KB/s should take >= 700ms, got ${elapsedMs}ms", elapsedMs >= 700L)
    }

    // -------------------------------------------------------------------------
    // 3. ProgressAggregator: resetProgress & resetGeneration race with tick
    // -------------------------------------------------------------------------

    @Test
    fun progressAggregator_resetProgress_clearsLiveStateAndPreventsStaleCheckpointOverwrite() = runBlocking {
        val injectedReset = AtomicBoolean(false)
        lateinit var aggregator: ProgressAggregator
        val checkpointDao = FakeCheckpointDao { downloads, _ ->
            // Simulate a concurrent reportAbsolute reset arriving mid-checkpoint.
            if (downloads.any { it.downloadId == 42L && it.downloadedBytes == 50_000L } &&
                injectedReset.compareAndSet(false, true)
            ) {
                aggregator.reportAbsolute(42L, 0L)
            }
        }
        val analyticsDao = FakeAnalyticsDao()
        aggregator = ProgressAggregator(checkpointDao, analyticsDao, testDispatchers())

        try {
            aggregator.register(
                downloadId = 42L,
                token = "tok-42",
                initialBytes = 0L,
                networkType = NetworkType.WIFI
            )
            aggregator.reportDelta(42L, 50_000L)
            // flushOnce forces checkpoint & analytics regardless of SystemClock.elapsedRealtime() == 0L.
            aggregator.flushOnce()
            assertTrue("Expected injected reset to run during checkpoint", injectedReset.get())

            // After concurrent reportAbsolute(42L, 0L), resetGeneration must have prevented
            // lastCheckpointedBytes from being stamped as 50_000L, and reporting 1_024L must flush cleanly.
            aggregator.reportDelta(42L, 1_024L)
            aggregator.flushOnce()
            assertEquals(1_024L, aggregator.liveBytes.value[42L])
            assertEquals(1_024L, checkpointDao.latestDownloadBytes[42L])

            // Explicit resetProgress must zero liveBytes, liveSpeeds, and persist 0 on next flushOnce.
            aggregator.resetProgress(42L, bytes = 0L)
            assertEquals(0L, aggregator.liveBytes.value[42L])
            assertEquals(0L, aggregator.liveSpeeds.value[42L])

            aggregator.flushOnce()
            assertEquals(0L, checkpointDao.latestDownloadBytes[42L])
            assertEquals(0L, aggregator.liveBytes.value[42L])
            assertTrue(analyticsDao.samples.isNotEmpty())
        } finally {
            aggregator.finalizeAndRemove(42L)
        }
    }

    // -------------------------------------------------------------------------
    // 4. HostProfileCache: recordThrottle steps all the way down to 1
    // -------------------------------------------------------------------------

    @Test
    fun hostProfileCache_recordThrottle_reducesCapDownToSingleConnection() {
        val cache = HostProfileCache()

        assertEquals(5, cache.recordThrottle("www.CDN.Example.com", activeConnections = 8))
        assertEquals(5, cache.effectiveMaxConnections("cdn.example.com", requested = 12))

        assertEquals(3, cache.recordThrottle("cdn.example.com", activeConnections = 5))
        assertEquals(2, cache.recordThrottle("cdn.example.com", activeConnections = 3))

        // Critical regression check: throttle at 2 connections must step down to 1, not stick at 2.
        assertEquals(1, cache.recordThrottle("cdn.example.com", activeConnections = 2))
        assertEquals(1, cache.autoConnectionCap("www.cdn.example.com"))
        assertEquals(1, cache.effectiveMaxConnections("cdn.example.com", requested = 8))

        // Repeated throttle at 1 stays safely at 1.
        assertEquals(1, cache.recordThrottle("cdn.example.com", activeConnections = 1))
        assertEquals(1, cache.autoConnectionCap("cdn.example.com"))
    }

    // -------------------------------------------------------------------------
    // 5. HttpPolicyInterceptor & OriginScope: Shared cloud domain isolation
    // -------------------------------------------------------------------------

    @Test
    fun httpPolicyInterceptor_stripsSensitiveHeadersAcrossSharedCloudTenantsButKeepsOwnSubdomain() {
        assertEquals("example.co.uk", OriginScope.registrableDomain("https://dl.example.co.uk/file.zip"))
        assertTrue(OriginScope.sameOrigin("https://example.com:443/a", "https://EXAMPLE.COM/b"))
        assertFalse(OriginScope.sameOrigin("https://a.example.com/a", "https://b.example.com/a"))

        fun runRedirectScenario(startUrl: String, redirectTarget: String): Request {
            val captured = CopyOnWriteArrayList<Request>()
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(HttpPolicyInterceptor())
                .addInterceptor { chain ->
                    val req = chain.request()
                    captured.add(req)
                    if (captured.size == 1) {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", redirectTarget)
                            .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("ok".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                }
                .build()

            val initial = Request.Builder()
                .url(startUrl)
                .header("Authorization", "Bearer secret-token")
                .header("Cookie", "sid=abc123")
                .header("Referer", startUrl)
                .header("User-Agent", "TylosTest/1.0")
                .build()
            client.newCall(initial).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals(2, captured.size)
            return captured[1]
        }

        // Shared cloud domains: bucket-a -> bucket-b MUST drop Authorization, Cookie, and Referer.
        val awsFinal = runRedirectScenario(
            startUrl = "https://bucket-a.s3.amazonaws.com/archive.zip",
            redirectTarget = "https://bucket-b.s3.amazonaws.com/archive.zip"
        )
        assertNull(awsFinal.header("Authorization"))
        assertNull(awsFinal.header("Cookie"))
        assertNull(awsFinal.header("Referer"))
        assertEquals("TylosTest/1.0", awsFinal.header("User-Agent"))

        val cloudfrontFinal = runRedirectScenario(
            startUrl = "https://tenant1.cloudfront.net/a.bin",
            redirectTarget = "https://tenant2.cloudfront.net/b.bin"
        )
        assertNull(cloudfrontFinal.header("Authorization"))
        assertNull(cloudfrontFinal.header("Cookie"))
        assertNull(cloudfrontFinal.header("Referer"))

        // Legitimate private HTTPS subdomain redirect: drop Authorization, keep Cookie & Referer.
        val subdomainFinal = runRedirectScenario(
            startUrl = "https://www.example.com/download/1",
            redirectTarget = "https://cdn.example.com/files/archive.zip"
        )
        assertNull(subdomainFinal.header("Authorization"))
        assertEquals("sid=abc123", subdomainFinal.header("Cookie"))
        assertEquals("https://www.example.com/download/1", subdomainFinal.header("Referer"))

        // Same-origin redirect: preserve all headers.
        val sameOriginFinal = runRedirectScenario(
            startUrl = "https://cdn.example.com/v1/archive.zip",
            redirectTarget = "https://cdn.example.com/v2/archive.zip"
        )
        assertEquals("Bearer secret-token", sameOriginFinal.header("Authorization"))
        assertEquals("sid=abc123", sameOriginFinal.header("Cookie"))
        assertEquals("https://cdn.example.com/v1/archive.zip", sameOriginFinal.header("Referer"))
    }

    @Test
    fun httpPolicyInterceptor_blocksCleartextWithoutOptInAndBlocksHttpsDowngrade() {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(HttpPolicyInterceptor())
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/downgrade") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "http://example.com/insecure.bin")
                        .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()

        // Cleartext without opt-in must throw CleartextPolicyException.
        try {
            client.newCall(Request.Builder().url("http://example.com/file.bin").build()).execute().close()
            fail("Expected CleartextPolicyException for HTTP without AllowHttpTag")
        } catch (_: CleartextPolicyException) {
            // expected
        }

        // HTTPS -> HTTP downgrade must throw even when AllowHttpTag(true) is attached.
        try {
            val req = Request.Builder()
                .url("https://example.com/downgrade")
                .tag(AllowHttpTag::class.java, AllowHttpTag(true))
                .build()
            client.newCall(req).execute().close()
            fail("Expected CleartextPolicyException for HTTPS->HTTP downgrade")
        } catch (_: CleartextPolicyException) {
            // expected
        }

        // Direct HTTP with AllowHttpTag(true) succeeds.
        val allowedReq = Request.Builder()
            .url("http://example.com/file.bin")
            .tag(AllowHttpTag::class.java, AllowHttpTag(true))
            .build()
        client.newCall(allowedReq).execute().use { resp ->
            assertEquals(200, resp.code)
        }
    }

    // -------------------------------------------------------------------------
    // 6. NativeProxyController: Authenticator.NONE & unowned SOCKS5 preservation
    // -------------------------------------------------------------------------

    @Test
    fun nativeProxyController_httpPerLinkWithoutUsername_usesAuthenticatorNoneAndNeverLeaksGlobalCreds() {
        val proxyServer = LocalHttpTestServer { req ->
            val auth = req.header("Proxy-Authorization")
            if (auth == null) {
                TestHttpResponse(
                    code = 407,
                    headers = mapOf("Proxy-Authenticate" to "Basic realm=\"TestProxy\""),
                    closeConnection = true
                )
            } else {
                TestHttpResponse(code = 200, body = auth.toByteArray(Charsets.UTF_8))
            }
        }

        proxyServer.use { proxy ->
            val controller = NativeProxyController(TransientSecretStore())
            controller.update(
                NativeProxyController.Config(
                    mode = NativeProxyController.Mode.HTTP,
                    host = "127.0.0.1",
                    port = proxy.port,
                    username = "globalUser",
                    password = "globalPassword"
                )
            )

            val baseClient = OkHttpClient.Builder()
                .proxySelector(controller)
                .proxyAuthenticator(controller.httpAuthenticator)
                .build()

            // Per-link HTTP proxy WITHOUT username must set Authenticator.NONE and not send globalUser.
            val unauthClient = controller.clientFor(
                baseClient = baseClient,
                perLink = PerLinkProxyConfig(
                    mode = PerLinkProxyMode.HTTP,
                    host = "127.0.0.1",
                    port = proxy.port,
                    username = null,
                    password = null
                ),
                downloadId = 1L
            )
            assertSame(Authenticator.NONE, unauthClient.proxyAuthenticator)

            unauthClient.newCall(Request.Builder().url("http://example.invalid/test.bin").build()).execute().use { resp ->
                assertEquals(407, resp.code)
            }
            assertEquals(1, proxy.requests.size)
            assertNull(proxy.requests[0].header("Proxy-Authorization"))

            // Per-link HTTP proxy WITH username sends its own credentials on 407 challenge.
            val authClient = controller.clientFor(
                baseClient = baseClient,
                perLink = PerLinkProxyConfig(
                    mode = PerLinkProxyMode.HTTP,
                    host = "127.0.0.1",
                    port = proxy.port,
                    username = "linkUser",
                    password = "linkPassword"
                ),
                downloadId = 2L
            )
            authClient.newCall(Request.Builder().url("http://example.invalid/test2.bin").build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(
                    Credentials.basic("linkUser", "linkPassword"),
                    resp.body?.string()
                )
            }
        }
    }

    @Test
    fun nativeProxyController_releasePerLinkProxy_preservesUnownedSocks5EntryAndFallsBackToRemainingOwner() {
        val controller = NativeProxyController(TransientSecretStore())
        val baseClient = OkHttpClient()

        // 1. Register an unowned SOCKS5 entry (downloadId = null).
        controller.clientFor(
            baseClient = baseClient,
            perLink = PerLinkProxyConfig(
                mode = PerLinkProxyMode.SOCKS5,
                host = "10.20.30.40",
                port = 1080,
                username = "unownedUser",
                password = "unownedPass"
            ),
            downloadId = null
        )

        // 2. Register an owned SOCKS5 entry on the same host:port.
        controller.clientFor(
            baseClient = baseClient,
            perLink = PerLinkProxyConfig(
                mode = PerLinkProxyMode.SOCKS5,
                host = "10.20.30.40",
                port = 1080,
                username = "ownedUser",
                password = "ownedPass"
            ),
            downloadId = 101L
        )

        val whileOwned = JvmAuthenticator.requestPasswordAuthentication(
            "10.20.30.40", null, 1080, "SOCKS5", "", ""
        )
        assertNotNull(whileOwned)
        assertEquals("ownedUser", whileOwned.userName)
        assertEquals("ownedPass", String(whileOwned.password))

        // 3. Releasing download 101L must restore the unowned entry instead of wiping it.
        controller.releasePerLinkProxy(101L)
        val afterRelease = JvmAuthenticator.requestPasswordAuthentication(
            "10.20.30.40", null, 1080, "SOCKS5", "", ""
        )
        assertNotNull(afterRelease)
        assertEquals("unownedUser", afterRelease.userName)
        assertEquals("unownedPass", String(afterRelease.password))

        // 4. Two owned downloads sharing a separate host:port without unowned entry:
        // releasing the second restores the first, and releasing the first clears auth.
        controller.clientFor(
            baseClient = baseClient,
            perLink = PerLinkProxyConfig(
                mode = PerLinkProxyMode.SOCKS5,
                host = "10.20.30.41",
                port = 1081,
                username = "dl201",
                password = "p201"
            ),
            downloadId = 201L
        )
        controller.clientFor(
            baseClient = baseClient,
            perLink = PerLinkProxyConfig(
                mode = PerLinkProxyMode.SOCKS5,
                host = "10.20.30.41",
                port = 1081,
                username = "dl202",
                password = "p202"
            ),
            downloadId = 202L
        )

        controller.releasePerLinkProxy(202L)
        val remainingOwner = JvmAuthenticator.requestPasswordAuthentication(
            "10.20.30.41", null, 1081, "SOCKS5", "", ""
        )
        assertNotNull(remainingOwner)
        assertEquals("dl201", remainingOwner.userName)

        controller.releasePerLinkProxy(201L)
        val cleared = JvmAuthenticator.requestPasswordAuthentication(
            "10.20.30.41", null, 1081, "SOCKS5", "", ""
        )
        assertNull(cleared)
    }
}