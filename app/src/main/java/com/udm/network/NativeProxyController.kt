package com.udm.network

import android.util.Base64
import com.udm.common.PerLinkProxyMode
import com.udm.data.AppSettings
import com.udm.data.TransientSecretStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Authenticator as JvmAuthenticator
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

data class SiteProfileRecord(
    val host: String,
    val maxConnections: Int = 0,
    val speedLimitBytesPerSecond: Long = 0L,
    val wifiOnly: Boolean = false,
    val bypassProxy: Boolean = false,
    val userAgent: String = "",
    val referer: String = "",
    val authUsername: String = "",
    val encryptedAuthPassword: String? = null
)

data class RuntimeSiteProfile(
    val host: String,
    val maxConnections: Int,
    val speedLimitBytesPerSecond: Long,
    val wifiOnly: Boolean,
    val bypassProxy: Boolean,
    val userAgent: String,
    val referer: String,
    val authUsername: String,
    val authPassword: String?
)

data class ProxySnapshot(
    val config: NativeProxyController.Config = NativeProxyController.Config(),
    val bypassHosts: List<String> = emptyList(),
    val applyToBrowser: Boolean = true,
    val generation: Long = 0L
)

data class ParsedProxyEndpoint(
    val mode: NativeProxyController.Mode?,
    val host: String,
    val port: Int?
)

data class PerLinkProxyConfig(
    val mode: PerLinkProxyMode = PerLinkProxyMode.DEFAULT,
    val host: String = "",
    val port: Int = 0,
    val username: String? = null,
    val password: String? = null
)

sealed interface ProxyTestResult {
    data class Success(val latencyMs: Long, val httpCode: Int) : ProxyTestResult
    data object InvalidConfig : ProxyTestResult
    data object AuthFailed : ProxyTestResult
    data object Timeout : ProxyTestResult
    data object Unreachable : ProxyTestResult
    data class UpstreamError(val httpCode: Int) : ProxyTestResult
    data class Failed(val reason: String) : ProxyTestResult
}

object SiteProfileCodec {
    fun decode(json: String): List<SiteProfileRecord> = runCatching {
        val array = JSONArray(json)
        (0 until array.length()).mapNotNull { index ->
            val o = array.optJSONObject(index) ?: return@mapNotNull null
            val host = normalizeHost(o.optString("host"))
            if (host.isBlank()) return@mapNotNull null
            SiteProfileRecord(
                host = host,
                maxConnections = o.optInt("maxConnections", 0).coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST),
                speedLimitBytesPerSecond = o.optLong("speedLimit", 0L).coerceAtLeast(0L),
                wifiOnly = o.optBoolean("wifiOnly", false),
                bypassProxy = o.optBoolean("bypassProxy", false),
                userAgent = o.optString("userAgent").take(1024),
                referer = o.optString("referer").take(2048),
                authUsername = o.optString("authUsername").take(256),
                encryptedAuthPassword = o.optString("authSecret").takeIf { it.isNotBlank() }
            )
        }.distinctBy { it.host }
    }.getOrDefault(emptyList())

    fun encode(profiles: List<SiteProfileRecord>): String {
        val array = JSONArray()
        profiles.distinctBy { normalizeHost(it.host) }.take(100).forEach { p ->
            val host = normalizeHost(p.host)
            if (host.isBlank()) return@forEach
            array.put(JSONObject().apply {
                put("host", host)
                put("maxConnections", p.maxConnections.coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST))
                put("speedLimit", p.speedLimitBytesPerSecond.coerceAtLeast(0L))
                put("wifiOnly", p.wifiOnly)
                put("bypassProxy", p.bypassProxy)
                put("userAgent", p.userAgent.take(1024))
                put("referer", p.referer.take(2048))
                put("authUsername", p.authUsername.take(256))
                p.encryptedAuthPassword?.let { put("authSecret", it) }
            })
        }
        return array.toString()
    }

    fun normalizeHost(value: String): String {
        val cleaned = value.trim().lowercase(Locale.US).removePrefix("https://").removePrefix("http://")
            .substringBefore('/').substringBefore(':').removePrefix("www.")
        if (cleaned.length > 253 || cleaned.isBlank() || cleaned.any { it.isWhitespace() }) return ""
        return cleaned.takeIf { it.contains('.') || it == "localhost" } ?: ""
    }
}

/** Runtime proxy selector shared by both OkHttp clients; updates take effect without rebuilding clients. */
@Singleton
class NativeProxyController @Inject constructor(
    private val transientSecretStore: TransientSecretStore
) : ProxySelector() {
    enum class Mode { OFF, SYSTEM, HTTP, SOCKS5 }

    data class Config(
        val mode: Mode = Mode.OFF,
        val host: String = "",
        val port: Int = 0,
        val username: String? = null,
        val password: String? = null
    )

    companion object {
        private const val TEST_PROBE_URL = "https://connectivitycheck.gstatic.com/generate_204"
        private const val TEST_CONNECT_TIMEOUT_SEC = 8L
        private const val TEST_READ_TIMEOUT_SEC = 8L
        private const val TEST_CALL_TIMEOUT_SEC = 12L
        private const val MAX_PER_LINK_SOCKS_ENTRIES = 64

        fun normalizeProxyHost(raw: String): String {
            val trimmed = raw.trim().lowercase(Locale.US)
            return if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
                trimmed.substring(1, trimmed.length - 1)
            } else {
                trimmed
            }
        }

        fun isValidHostAndPort(rawHost: String, port: Int): Boolean {
            val host = normalizeProxyHost(rawHost)
            return host.isNotBlank() &&
                    host.length <= 253 &&
                    host.none { it.isWhitespace() || it in "/@#" } &&
                    port in 1..65535
        }

        fun parseEndpoint(raw: String): ParsedProxyEndpoint? {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return null

            var detectedMode: Mode? = null
            var rest = trimmed
            val lower = trimmed.lowercase(Locale.US)
            when {
                lower.startsWith("socks5://") -> {
                    detectedMode = Mode.SOCKS5
                    rest = trimmed.substring(9)
                }
                lower.startsWith("socks://") -> {
                    detectedMode = Mode.SOCKS5
                    rest = trimmed.substring(8)
                }
                lower.startsWith("http://") -> {
                    detectedMode = Mode.HTTP
                    rest = trimmed.substring(7)
                }
                lower.startsWith("https://") -> {
                    detectedMode = Mode.HTTP
                    rest = trimmed.substring(8)
                }
            }
            rest = rest.substringBefore('/').substringBefore('?').substringBefore('#').trim()
            if (rest.contains('@')) {
                rest = rest.substringAfterLast('@')
            }
            if (rest.isBlank()) return null

            var hostPart = rest
            var portPart: Int? = null

            if (rest.startsWith("[")) {
                val closeIdx = rest.indexOf(']')
                if (closeIdx <= 1) return null
                hostPart = rest.substring(1, closeIdx)
                val afterBracket = rest.substring(closeIdx + 1)
                if (afterBracket.startsWith(":")) {
                    portPart = afterBracket.substring(1).toIntOrNull()?.takeIf { it in 1..65535 }
                }
            } else {
                val colonCount = rest.count { it == ':' }
                if (colonCount == 1) {
                    val left = rest.substringBefore(':').trim()
                    val right = rest.substringAfter(':').trim()
                    val parsedPort = right.toIntOrNull()?.takeIf { it in 1..65535 }
                    if (left.isNotBlank() && parsedPort != null) {
                        hostPart = left
                        portPart = parsedPort
                    }
                }
            }

            if (detectedMode == null && portPart == null) return null
            val cleanHost = normalizeProxyHost(hostPart)
            if (cleanHost.isBlank() || cleanHost.any { it.isWhitespace() || it in "/@#" }) return null
            return ParsedProxyEndpoint(mode = detectedMode, host = cleanHost, port = portPart)
        }
    }

    private val current = AtomicReference(Config())
    private val profiles = AtomicReference<List<RuntimeSiteProfile>>(emptyList())
    private val pools = CopyOnWriteArrayList<ConnectionPool>()
    private val generationCounter = AtomicLong(0L)
    private val socksAuthLock = Any()
    private val testSocksAuth = AtomicReference<Config?>(null)
    private val perLinkSocksAuth = ConcurrentHashMap<String, Config>()
    private val perLinkSocksUnowned = HashMap<String, Config>()
    private val perLinkSocksByDownload = HashMap<Long, Pair<String, Config>>()
    private val perLinkSocksOwners = HashMap<String, LinkedHashSet<Long>>()
    private val testMutex = Mutex()

    @Volatile private var configuredNativeSecretBlob: String? = null
    @Volatile private var configuredNativeUsername: String = ""
    @Volatile private var configuredProfilesJson: String? = null
    @Volatile private var cachedProxySecret: String? = null
    @Volatile private var socksAuthInstalled: Boolean = false
    @Volatile private var applyToBrowserEnabled: Boolean = true

    val httpAuthenticator: Authenticator = Authenticator { _: Route?, response: Response ->
        val c = current.get()
        if (c.mode != Mode.HTTP || c.username.isNullOrBlank() || response.request.header("Proxy-Authorization") != null) {
            null
        } else {
            response.request.newBuilder()
                .header("Proxy-Authorization", Credentials.basic(c.username, c.password.orEmpty()))
                .build()
        }
    }

    private val jvmAuth = object : JvmAuthenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            val protocol = requestingProtocol
            val isSocks = protocol.equals("SOCKS5", ignoreCase = true) ||
                    protocol.equals("SOCKS", ignoreCase = true)
            if (!isSocks) return null

            val host = normalizeProxyHost(requestingHost.orEmpty())
            val port = requestingPort
            testSocksAuth.get()?.let { t ->
                if (!t.username.isNullOrBlank() &&
                    host.equals(t.host, ignoreCase = true) &&
                    port == t.port
                ) {
                    return PasswordAuthentication(t.username, t.password.orEmpty().toCharArray())
                }
            }

            perLinkSocksAuth["$host:$port"]?.let { p ->
                if (!p.username.isNullOrBlank()) {
                    return PasswordAuthentication(p.username, p.password.orEmpty().toCharArray())
                }
            }

            val c = current.get()
            if (c.mode != Mode.SOCKS5 || c.username.isNullOrBlank() ||
                !host.equals(c.host, ignoreCase = true) ||
                port != c.port
            ) {
                return null
            }
            return PasswordAuthentication(c.username, c.password.orEmpty().toCharArray())
        }
    }

    fun register(pool: ConnectionPool) {
        pools.addIfAbsent(pool)
    }

    fun bypassHosts(): List<String> =
        profiles.get()
            .asSequence()
            .filter { it.bypassProxy }
            .map { it.host }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()

    fun snapshot(): ProxySnapshot = ProxySnapshot(
        config = current.get(),
        bypassHosts = bypassHosts(),
        applyToBrowser = applyToBrowserEnabled,
        generation = generationCounter.get()
    )

    @Synchronized
    fun configure(stored: AppSettings) {
        val mode = runCatching { Mode.valueOf(stored.nativeProxyMode) }.getOrDefault(Mode.OFF)
        configuredNativeUsername = stored.nativeProxyUsername.trim()
        if (applyToBrowserEnabled != stored.nativeProxyApplyToBrowser) {
            applyToBrowserEnabled = stored.nativeProxyApplyToBrowser
            generationCounter.incrementAndGet()
        }
        if (configuredNativeSecretBlob != stored.nativeProxySecretBlob) {
            configuredNativeSecretBlob = stored.nativeProxySecretBlob
            cachedProxySecret = stored.nativeProxySecretBlob?.let { encoded ->
                runCatching {
                    transientSecretStore.unseal(Base64.decode(encoded, Base64.NO_WRAP))
                }.getOrNull()
            }
        }
        update(
            Config(
                mode = mode,
                host = stored.nativeProxyHost,
                port = stored.nativeProxyPort,
                username = stored.nativeProxyUsername.takeIf { it.isNotBlank() },
                password = cachedProxySecret
            )
        )
        if (configuredProfilesJson != stored.siteProfilesJson) {
            configuredProfilesJson = stored.siteProfilesJson
            val decoded = SiteProfileCodec.decode(stored.siteProfilesJson).map { record ->
                val auth = record.encryptedAuthPassword?.let { encoded ->
                    runCatching {
                        transientSecretStore.unseal(Base64.decode(encoded, Base64.NO_WRAP))
                    }.getOrNull()
                }
                RuntimeSiteProfile(
                    host = record.host,
                    maxConnections = record.maxConnections,
                    speedLimitBytesPerSecond = record.speedLimitBytesPerSecond,
                    wifiOnly = record.wifiOnly,
                    bypassProxy = record.bypassProxy,
                    userAgent = record.userAgent,
                    referer = record.referer,
                    authUsername = record.authUsername,
                    authPassword = auth
                )
            }
            updateProfiles(decoded)
        }
    }

    fun updateProfiles(value: List<RuntimeSiteProfile>) {
        val safe = value.take(100)
        if (profiles.getAndSet(safe) != safe) {
            generationCounter.incrementAndGet()
            pools.forEach { runCatching { it.evictAll() } }
        }
    }

    fun siteProfile(host: String): RuntimeSiteProfile? =
        profiles.get()
            .filter { matchesHost(host, it.host) }
            .maxByOrNull { it.host.length }

    val siteProfileInterceptor: Interceptor = Interceptor { chain ->
        val request = chain.request()
        val profile = siteProfile(request.url.host)
        if (profile == null) {
            chain.proceed(request)
        } else {
            val builder = request.newBuilder()
            profile.userAgent.takeIf { it.isNotBlank() }?.let { builder.header("User-Agent", it) }
            profile.referer.takeIf { it.isNotBlank() }?.let { builder.header("Referer", it) }
            val normalizedRequestHost = request.url.host.lowercase(Locale.US).removePrefix("www.")
            if (normalizedRequestHost == profile.host &&
                profile.authUsername.isNotBlank() && !profile.authPassword.isNullOrEmpty() &&
                request.header("Authorization") == null
            ) {
                builder.header("Authorization", Credentials.basic(profile.authUsername, profile.authPassword))
            }
            chain.proceed(builder.build())
        }
    }

    private fun matchesHost(requestHost: String, profileHost: String): Boolean {
        val host = requestHost.lowercase(Locale.US).removePrefix("www.")
        return host == profileHost || host.endsWith(".$profileHost")
    }

    @Synchronized
    fun update(config: Config) {
        val normalizedHost = normalizeProxyHost(config.host)
        val safe = when (config.mode) {
            Mode.HTTP, Mode.SOCKS5 -> if (!isValidHostAndPort(normalizedHost, config.port)) {
                Config()
            } else {
                config.copy(host = normalizedHost)
            }
            else -> Config(mode = config.mode)
        }
        if (current.get() == safe) return
        current.set(safe)
        generationCounter.incrementAndGet()
        synchronized(socksAuthLock) {
            syncJvmAuthenticatorLocked()
        }
        pools.forEach { runCatching { it.evictAll() } }
    }

    /**
     * Tests proxy connectivity in isolation without touching [current] or active download [pools].
     * If [typedPassword] is blank and [username] matches the saved proxy username, the sealed saved
     * password is used automatically.
     */
    suspend fun testProxy(
        mode: Mode,
        rawHost: String,
        port: Int,
        username: String,
        typedPassword: String
    ): ProxyTestResult = testMutex.withLock {
        withContext(Dispatchers.IO) {
            val normalizedHost = normalizeProxyHost(rawHost)
            if (mode == Mode.HTTP || mode == Mode.SOCKS5) {
                if (!isValidHostAndPort(normalizedHost, port)) {
                    return@withContext ProxyTestResult.InvalidConfig
                }
            }

            val safeUsername = username.trim().filter { it >= ' ' && it != '\u007f' }.take(256)
                .takeIf { it.isNotBlank() }
            val effectivePassword = when {
                safeUsername == null -> null
                typedPassword.isNotEmpty() -> typedPassword
                safeUsername == configuredNativeUsername -> cachedProxySecret
                else -> null
            }

            val tempPool = ConnectionPool(0, 1, TimeUnit.SECONDS)
            val authAttempted = AtomicBoolean(false)
            val testHttpAuthenticator = Authenticator { _: Route?, response: Response ->
                if (mode != Mode.HTTP ||
                    safeUsername.isNullOrBlank() ||
                    response.request.header("Proxy-Authorization") != null ||
                    !authAttempted.compareAndSet(false, true)
                ) {
                    null
                } else {
                    response.request.newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(safeUsername, effectivePassword.orEmpty()))
                        .build()
                }
            }

            val clientBuilder = OkHttpClient.Builder()
                .connectionPool(tempPool)
                .connectTimeout(TEST_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(TEST_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(TEST_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .callTimeout(TEST_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .proxyAuthenticator(testHttpAuthenticator)

            when (mode) {
                Mode.OFF -> clientBuilder.proxy(Proxy.NO_PROXY)
                Mode.SYSTEM -> clientBuilder.proxySelector(
                    getDefault()?.takeUnless { it === this@NativeProxyController } ?: NO_OP_SELECTOR
                )
                Mode.HTTP -> clientBuilder.proxy(
                    Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(normalizedHost, port))
                )
                Mode.SOCKS5 -> clientBuilder.proxy(
                    Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(normalizedHost, port))
                )
            }

            val installSocksTestAuth =
                mode == Mode.SOCKS5 && !safeUsername.isNullOrBlank() && !effectivePassword.isNullOrEmpty()
            if (installSocksTestAuth) {
                synchronized(socksAuthLock) {
                    testSocksAuth.set(
                        Config(
                            mode = Mode.SOCKS5,
                            host = normalizedHost,
                            port = port,
                            username = safeUsername,
                            password = effectivePassword
                        )
                    )
                    syncJvmAuthenticatorLocked()
                }
            }

            val testClient = clientBuilder.build()
            val request = Request.Builder()
                .url(TEST_PROBE_URL)
                .head()
                .header("Cache-Control", "no-cache")
                .build()
            val call = testClient.newCall(request)
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { call.cancel() }
            }

            val startedNs = System.nanoTime()
            try {
                call.execute().use { resp ->
                    val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                    when {
                        resp.code == 407 -> ProxyTestResult.AuthFailed
                        resp.code in 200..399 -> ProxyTestResult.Success(elapsedMs, resp.code)
                        resp.code == 502 || resp.code == 503 || resp.code == 504 ->
                            ProxyTestResult.UpstreamError(resp.code)
                        else -> ProxyTestResult.Success(elapsedMs, resp.code)
                    }
                }
            } catch (_: SocketTimeoutException) {
                ProxyTestResult.Timeout
            } catch (_: UnknownHostException) {
                ProxyTestResult.Unreachable
            } catch (_: ConnectException) {
                ProxyTestResult.Unreachable
            } catch (e: SocketException) {
                val msg = e.message.orEmpty().lowercase(Locale.US)
                when {
                    "auth" in msg || "socks" in msg && ("denied" in msg || "method" in msg) ->
                        ProxyTestResult.AuthFailed
                    "refused" in msg || "unreachable" in msg || "reset" in msg ->
                        ProxyTestResult.Unreachable
                    else -> ProxyTestResult.Failed(e.javaClass.simpleName)
                }
            } catch (e: IOException) {
                val msg = e.message.orEmpty().lowercase(Locale.US)
                when {
                    "407" in msg || "proxy authentication" in msg -> ProxyTestResult.AuthFailed
                    "timeout" in msg -> ProxyTestResult.Timeout
                    "socks" in msg && "auth" in msg -> ProxyTestResult.AuthFailed
                    else -> ProxyTestResult.Failed(e.javaClass.simpleName)
                }
            } catch (e: Exception) {
                ProxyTestResult.Failed(e.javaClass.simpleName)
            } finally {
                cancelHandle?.dispose()
                runCatching { tempPool.evictAll() }
                if (installSocksTestAuth) {
                    synchronized(socksAuthLock) {
                        testSocksAuth.set(null)
                        syncJvmAuthenticatorLocked()
                    }
                }
            }
        }
    }

    fun sealPerLinkPassword(aliasKey: String, rawPassword: String?): String? {
        val password = rawPassword?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            Base64.encodeToString(transientSecretStore.seal(aliasKey, password), Base64.NO_WRAP)
        }.getOrNull()
    }

    fun resolvePerLinkProxy(
        modeRaw: String?,
        host: String?,
        port: Int,
        username: String?,
        passwordBlob: String?
    ): PerLinkProxyConfig {
        val mode = PerLinkProxyMode.fromRaw(modeRaw)
        if (mode == PerLinkProxyMode.DEFAULT || mode == PerLinkProxyMode.DIRECT) {
            return PerLinkProxyConfig(mode = mode)
        }
        val normalizedHost = normalizeProxyHost(host.orEmpty())
        if (!isValidHostAndPort(normalizedHost, port)) {
            return PerLinkProxyConfig(mode = PerLinkProxyMode.DEFAULT)
        }
        val safeUser = username?.trim()?.filter { it >= ' ' && it != '\u007f' }?.take(256)?.takeIf { it.isNotBlank() }
        val password = if (safeUser != null && !passwordBlob.isNullOrBlank()) {
            runCatching {
                transientSecretStore.unseal(Base64.decode(passwordBlob, Base64.NO_WRAP))
            }.getOrNull()
        } else {
            null
        }
        return PerLinkProxyConfig(
            mode = mode,
            host = normalizedHost,
            port = port,
            username = safeUser,
            password = password
        )
    }

    /**
     * Returns a lightweight derived client sharing OkHttp's Dispatcher and ConnectionPool.
     * For [PerLinkProxyMode.DEFAULT], returns [baseClient] untouched with zero overhead.
     */
    fun clientFor(
        baseClient: OkHttpClient,
        perLink: PerLinkProxyConfig,
        downloadId: Long? = null
    ): OkHttpClient {
        if (perLink.mode != PerLinkProxyMode.SOCKS5 && downloadId != null) {
            releasePerLinkProxy(downloadId)
        }
        return when (perLink.mode) {
            PerLinkProxyMode.DEFAULT -> baseClient
            PerLinkProxyMode.DIRECT -> baseClient.newBuilder()
                .proxySelector(NO_OP_SELECTOR)
                .proxy(Proxy.NO_PROXY)
                .build()
            PerLinkProxyMode.HTTP -> {
                if (!isValidHostAndPort(perLink.host, perLink.port)) return baseClient
                val builder = baseClient.newBuilder()
                    .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(perLink.host, perLink.port)))
                if (!perLink.username.isNullOrBlank()) {
                    val user = perLink.username
                    val pass = perLink.password.orEmpty()
                    builder.proxyAuthenticator { _: Route?, response: Response ->
                        if (response.request.header("Proxy-Authorization") != null) {
                            null
                        } else {
                            response.request.newBuilder()
                                .header("Proxy-Authorization", Credentials.basic(user, pass))
                                .build()
                        }
                    }
                } else {
                    builder.proxyAuthenticator(Authenticator.NONE)
                }
                builder.build()
            }
            PerLinkProxyMode.SOCKS5 -> {
                if (!isValidHostAndPort(perLink.host, perLink.port)) return baseClient
                if (!perLink.username.isNullOrBlank() && !perLink.password.isNullOrEmpty()) {
                    val key = "${perLink.host}:${perLink.port}"
                    val cfg = Config(
                        mode = Mode.SOCKS5,
                        host = perLink.host,
                        port = perLink.port,
                        username = perLink.username,
                        password = perLink.password
                    )
                    synchronized(socksAuthLock) {
                        if (downloadId != null) {
                            releasePerLinkProxyLocked(downloadId)
                        }
                        if (perLinkSocksAuth.size >= MAX_PER_LINK_SOCKS_ENTRIES && !perLinkSocksAuth.containsKey(key)) {
                            val evictableKeys = perLinkSocksAuth.keys.filter { k ->
                                perLinkSocksOwners[k].isNullOrEmpty()
                            }
                            evictableKeys.forEach { k ->
                                perLinkSocksAuth.remove(k)
                                perLinkSocksUnowned.remove(k)
                            }
                        }
                        perLinkSocksAuth[key] = cfg
                        if (downloadId != null) {
                            perLinkSocksByDownload[downloadId] = key to cfg
                            perLinkSocksOwners.getOrPut(key) { LinkedHashSet() }.add(downloadId)
                        } else {
                            perLinkSocksUnowned[key] = cfg
                        }
                        syncJvmAuthenticatorLocked()
                    }
                } else if (downloadId != null) {
                    releasePerLinkProxy(downloadId)
                }
                baseClient.newBuilder()
                    .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(perLink.host, perLink.port)))
                    .build()
            }
        }
    }

    fun releasePerLinkProxy(downloadId: Long) {
        synchronized(socksAuthLock) {
            if (releasePerLinkProxyLocked(downloadId)) {
                syncJvmAuthenticatorLocked()
            }
        }
    }

    private fun releasePerLinkProxyLocked(downloadId: Long): Boolean {
        val prev = perLinkSocksByDownload.remove(downloadId) ?: return false
        val (key, _) = prev
        val owners = perLinkSocksOwners[key]
        owners?.remove(downloadId)
        if (owners.isNullOrEmpty()) {
            perLinkSocksOwners.remove(key)
            val unownedCfg = perLinkSocksUnowned[key]
            if (unownedCfg != null) {
                perLinkSocksAuth[key] = unownedCfg
            } else {
                perLinkSocksAuth.remove(key)
            }
        } else {
            owners.lastOrNull()?.let { remainingId ->
                perLinkSocksByDownload[remainingId]?.second?.let { remainingCfg ->
                    perLinkSocksAuth[key] = remainingCfg
                }
            }
        }
        return true
    }

    private fun syncJvmAuthenticatorLocked() {
        val activeNeedsAuth = current.get().let {
            it.mode == Mode.SOCKS5 && !it.username.isNullOrBlank() && !it.password.isNullOrEmpty()
        }
        val testNeedsAuth = testSocksAuth.get() != null
        val perLinkNeedsAuth = perLinkSocksAuth.isNotEmpty()
        val shouldInstall = activeNeedsAuth || testNeedsAuth || perLinkNeedsAuth
        if (shouldInstall && !socksAuthInstalled) {
            JvmAuthenticator.setDefault(jvmAuth)
            socksAuthInstalled = true
        } else if (!shouldInstall && socksAuthInstalled) {
            JvmAuthenticator.setDefault(null)
            socksAuthInstalled = false
        }
    }

    override fun select(uri: URI): List<Proxy> {
        if (uri.host?.let { siteProfile(it)?.bypassProxy } == true) return listOf(Proxy.NO_PROXY)
        val c = current.get()
        return when (c.mode) {
            Mode.OFF -> listOf(Proxy.NO_PROXY)
            Mode.SYSTEM -> runCatching {
                getDefault()?.takeUnless { it === this }?.select(uri)
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: listOf(Proxy.NO_PROXY)
            Mode.HTTP -> listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(c.host, c.port)))
            Mode.SOCKS5 -> listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(c.host, c.port)))
        }
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        runCatching { getDefault()?.takeUnless { it === this }?.connectFailed(uri, sa, ioe) }
    }

    private object NO_OP_SELECTOR : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }
}