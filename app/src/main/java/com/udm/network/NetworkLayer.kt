package com.udm.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.udm.common.*
import com.udm.download.ActiveTransferRegistry
import com.udm.storage.FileNameSanitizer
import com.udm.storage.SmartAutoRenamer
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton
import javax.net.SocketFactory

data class AllowHttpTag(val allowed: Boolean)

class CleartextPolicyException(message: String) : IOException(message)

object OriginScope {
    private val THREE_LABEL_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk", "co.jp", "or.jp", "ne.jp",
        "com.au", "net.au", "org.au", "co.nz", "com.br", "com.cn", "com.tr", "co.ir"
    )
    fun registrableDomain(url: String): String? {
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.US) ?: return null
        if (host.contains(':')) return host // IPv6 literal
        val labels = host.split('.').filter { it.isNotEmpty() }
        if (labels.size == 4 && labels.all { it.toIntOrNull() in 0..255 }) {
            return host // IPv4 literal
        }
        if (labels.size < 2) return host
        val lastTwo = labels.takeLast(2).joinToString(".")
        return if (lastTwo in THREE_LABEL_SUFFIXES && labels.size >= 3) {
            labels.takeLast(3).joinToString(".")
        } else {
            lastTwo
        }
    }

    fun sameOrigin(a: String, b: String): Boolean {
        val ua = a.toHttpUrlOrNull() ?: return false
        val ub = b.toHttpUrlOrNull() ?: return false
        return ua.scheme.equals(ub.scheme, ignoreCase = true) &&
                ua.host.equals(ub.host, ignoreCase = true) &&
                ua.port == ub.port
    }
}

class HttpPolicyInterceptor : Interceptor {
    companion object {
        private const val TAG = "HttpPolicy"
        private const val MAX_REDIRECTS = 10
        private val SHARED_TENANT_SUFFIXES = setOf(
            "amazonaws.com", "cloudfront.net", "googleusercontent.com", "googleapis.com",
            "github.io", "githubusercontent.com", "gitlab.io", "bitbucket.io",
            "herokuapp.com", "r2.dev", "pages.dev", "workers.dev", "cloudflarestorage.com",
            "azureedge.net", "windows.net", "netlify.app", "vercel.app",
            "firebaseapp.com", "web.app", "appspot.com", "backblazeb2.com",
            "digitaloceanspaces.com", "fastly.net", "akamaized.net", "b-cdn.net",
            "aliyuncs.com", "myqcloud.com", "oraclecloud.com", "linodeobjects.com",
            "wasabisys.com", "fly.dev", "onrender.com", "railway.app"
        )
    }

    private fun isSharedTenantHost(host: String): Boolean {
        val normalized = host.lowercase(Locale.US)
        return SHARED_TENANT_SUFFIXES.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        var currentRequest = chain.request()
        val allowHttp = currentRequest.tag(AllowHttpTag::class.java)?.allowed == true

        if (!currentRequest.isHttps && !allowHttp) {
            RedactingLogger.w(TAG, "Blocked cleartext request without opt-in")
            throw CleartextPolicyException("HTTP is not allowed for this download. Enable insecure HTTP for it first.")
        }

        var response = chain.proceed(currentRequest)
        var redirectCount = 0

        while (response.isRedirect && redirectCount < MAX_REDIRECTS) {
            val location = response.header("Location") ?: break
            val nextUrl = currentRequest.url.resolve(location) ?: break

            if (currentRequest.isHttps && !nextUrl.isHttps) {
                response.close()
                RedactingLogger.w(TAG, "Blocked HTTPS to HTTP downgrade redirect")
                throw CleartextPolicyException("This download tried to move from a secure to an insecure connection.")
            }
            if (!nextUrl.isHttps && !allowHttp) {
                response.close()
                RedactingLogger.w(TAG, "Blocked redirect to cleartext HTTP")
                throw CleartextPolicyException("Blocked redirect to cleartext HTTP.")
            }

            response.close()
            redirectCount++

            val prevUrlStr = currentRequest.url.toString()
            val nextUrlStr = nextUrl.toString()
            val sameOrigin = OriginScope.sameOrigin(prevUrlStr, nextUrlStr)
            val sharedTenant = isSharedTenantHost(currentRequest.url.host) || isSharedTenantHost(nextUrl.host)
            val sameHttpsRegistrableDomain = !sharedTenant &&
                    currentRequest.isHttps &&
                    nextUrl.isHttps &&
                    OriginScope.registrableDomain(prevUrlStr)?.let {
                        it == OriginScope.registrableDomain(nextUrlStr)
                    } == true

            val nextBuilder: Request.Builder = currentRequest.newBuilder().url(nextUrl)
            if (!sameOrigin) {
                nextBuilder.removeHeader("Authorization")
                if (!sameHttpsRegistrableDomain) {
                    nextBuilder.removeHeader("Cookie")
                    nextBuilder.removeHeader("Referer")
                }
            }
            currentRequest = nextBuilder.build()
            response = chain.proceed(currentRequest)
        }

        if (response.isRedirect && redirectCount >= MAX_REDIRECTS) {
            response.close()
            throw IOException("Too many redirects")
        }

        return response
    }
}

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class SegmentedHttpClient

object CachingDns : Dns {
    private const val TTL_MS = 60_000L
    private const val MAX_ENTRIES = 128

    private data class Entry(
        val addresses: List<InetAddress>,
        val expiresAtElapsedMs: Long
    )

    private val cache = ConcurrentHashMap<String, Entry>()

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.trim().lowercase(Locale.US)
        val now = SystemClock.elapsedRealtime()
        cache[key]?.let { entry ->
            if (now < entry.expiresAtElapsedMs && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }
        val resolved = Dns.SYSTEM.lookup(hostname)
        if (resolved.isNotEmpty()) {
            if (cache.size >= MAX_ENTRIES) {
                cache.entries.removeIf { it.value.expiresAtElapsedMs <= now }
                if (cache.size >= MAX_ENTRIES) {
                    cache.clear()
                }
            }
            cache[key] = Entry(resolved, now + TTL_MS)
        }
        return resolved
    }

    fun evict(hostname: String) {
        val key = hostname.trim().lowercase(Locale.US)
        if (key.isNotEmpty()) {
            cache.remove(key)
        }
    }

    fun clear() {
        cache.clear()
    }
}

private object TunedSocketFactory : SocketFactory() {
    private const val RECEIVE_BUFFER_BYTES = 512 * 1024
    private val delegate: SocketFactory = getDefault()

    private fun Socket.tune(): Socket = apply {
        runCatching { tcpNoDelay = true }
        runCatching { receiveBufferSize = RECEIVE_BUFFER_BYTES }
    }

    override fun createSocket(): Socket = delegate.createSocket().tune()

    override fun createSocket(host: String?, port: Int): Socket =
        delegate.createSocket(host, port).tune()

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        delegate.createSocket(host, port, localHost, localPort).tune()

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        delegate.createSocket(host, port).tune()

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        delegate.createSocket(address, port, localAddress, localPort).tune()
}

@Singleton
class HostProfileCache @Inject constructor() {
    private data class Profile(
        val maxConnectionsCap: Int,
        val updatedAtElapsedMs: Long
    )

    private val profiles = ConcurrentHashMap<String, Profile>()

    fun effectiveMaxConnections(host: String, requested: Int): Int {
        val safeReq = requested.coerceIn(1, NetworkModule.MAX_CONNECTIONS_PER_HOST)
        val key = normalizeKey(host)
        if (key.isEmpty()) return safeReq
        val profile = profiles[key] ?: return safeReq
        val age = SystemClock.elapsedRealtime() - profile.updatedAtElapsedMs
        if (age >= PROFILE_TTL_MS) {
            profiles.remove(key, profile)
            return safeReq
        }
        return minOf(safeReq, profile.maxConnectionsCap).coerceAtLeast(1)
    }

    fun autoConnectionCap(host: String): Int {
        val key = normalizeKey(host)
        val profile = profiles[key] ?: return NetworkModule.MAX_CONNECTIONS_PER_HOST
        if (SystemClock.elapsedRealtime() - profile.updatedAtElapsedMs >= PROFILE_TTL_MS) {
            profiles.remove(key, profile)
            return NetworkModule.MAX_CONNECTIONS_PER_HOST
        }
        return profile.maxConnectionsCap.coerceIn(1, NetworkModule.MAX_CONNECTIONS_PER_HOST)
    }

    fun recordThrottle(host: String, activeConnections: Int): Int {
        val key = normalizeKey(host)
        val currentBase = activeConnections.coerceIn(1, NetworkModule.MAX_CONNECTIONS_PER_HOST)
        val reduced = maxOf(MIN_THROTTLED_CONNECTIONS, (currentBase * 2) / 3)
            .coerceAtMost(maxOf(1, currentBase - 1))
        if (key.isEmpty()) return reduced

        val now = SystemClock.elapsedRealtime()
        trimIfNeeded(now)
        var effective = reduced
        profiles.compute(key) { _, existing ->
            val nextCap = if (existing != null && (now - existing.updatedAtElapsedMs) < PROFILE_TTL_MS) {
                minOf(existing.maxConnectionsCap, reduced).coerceAtLeast(1)
            } else {
                reduced.coerceAtLeast(1)
            }
            effective = nextCap
            Profile(maxConnectionsCap = nextCap, updatedAtElapsedMs = now)
        }
        RedactingLogger.w("HostProfile", "Throttled host cap -> $effective connections")
        return effective
    }

    fun recordSuccess(host: String, usedConnections: Int) {
        val key = normalizeKey(host)
        if (key.isEmpty()) return
        val existing = profiles[key] ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - existing.updatedAtElapsedMs >= PROFILE_TTL_MS) {
            profiles.remove(key, existing)
            return
        }
        if (now - existing.updatedAtElapsedMs < RECOVERY_COOLDOWN_MS) return
        val nextCap = maxOf(
            existing.maxConnectionsCap + 1,
            usedConnections.coerceIn(1, NetworkModule.MAX_CONNECTIONS_PER_HOST)
        ).coerceAtMost(NetworkModule.MAX_CONNECTIONS_PER_HOST)
        if (nextCap >= NetworkModule.MAX_CONNECTIONS_PER_HOST) {
            profiles.remove(key, existing)
        } else {
            profiles.replace(key, existing, Profile(maxConnectionsCap = nextCap, updatedAtElapsedMs = now))
        }
    }

    private fun trimIfNeeded(now: Long) {
        if (profiles.size < MAX_ENTRIES) return
        profiles.entries.removeIf { (now - it.value.updatedAtElapsedMs) >= PROFILE_TTL_MS }
        if (profiles.size >= MAX_ENTRIES) {
            profiles.clear()
        }
    }

    private fun normalizeKey(host: String): String =
        host.trim().lowercase(Locale.US).removePrefix("www.")

    private companion object {
        const val MAX_ENTRIES = 128
        const val MIN_THROTTLED_CONNECTIONS = 2
        const val PROFILE_TTL_MS = 10L * 60L * 1000L
        const val RECOVERY_COOLDOWN_MS = 2L * 60L * 1000L
    }
}

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    const val MAX_TOTAL_CONNECTIONS = 48
    const val MAX_CONNECTIONS_PER_HOST = 16

    @Provides
    @Singleton
    fun provideOkHttpClient(proxyController: NativeProxyController): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = MAX_TOTAL_CONNECTIONS * 2
            maxRequestsPerHost = MAX_CONNECTIONS_PER_HOST * 2
        }
        val pool = ConnectionPool(20, 5, TimeUnit.MINUTES)
        proxyController.register(pool)
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .proxySelector(proxyController)
            .proxyAuthenticator(proxyController.httpAuthenticator)
            .connectionPool(pool)
            .socketFactory(TunedSocketFactory)
            .dns(CachingDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(HttpPolicyInterceptor())
            .addInterceptor(proxyController.siteProfileInterceptor)
            .addInterceptor { chain ->
                val request = chain.request()
                RedactingLogger.d("Http", "${request.method} ${RedactingLogger.redactUrl(request.url.toString())}")
                chain.proceed(request)
            }
            .build()
    }

    @Provides
    @Singleton
    @SegmentedHttpClient
    fun provideSegmentedOkHttpClient(proxyController: NativeProxyController): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = MAX_TOTAL_CONNECTIONS * 2
            maxRequestsPerHost = MAX_CONNECTIONS_PER_HOST * 2
        }
        val pool = ConnectionPool(MAX_TOTAL_CONNECTIONS, 5, TimeUnit.MINUTES)
        proxyController.register(pool)
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .proxySelector(proxyController)
            .proxyAuthenticator(proxyController.httpAuthenticator)
            .connectionPool(pool)
            .socketFactory(TunedSocketFactory)
            .protocols(listOf(Protocol.HTTP_1_1))
            .dns(CachingDns)
            .connectTimeout(22, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(HttpPolicyInterceptor())
            .addInterceptor(proxyController.siteProfileInterceptor)
            .addInterceptor { chain ->
                val request = chain.request()
                RedactingLogger.d("HttpSeg", "${request.method} ${RedactingLogger.redactUrl(request.url.toString())}")
                chain.proceed(request)
            }
            .build()
    }
}

data class ConnectivitySnapshot(
    val isConnected: Boolean,
    val type: NetworkType,
    val isMetered: Boolean = false,
    val isVpnActive: Boolean = false
) {
    val isWifi: Boolean get() = type == NetworkType.WIFI
}

@Singleton
class ConnectivityObserver @Inject constructor(
    @ApplicationContext private val context: Context
) {
    fun current(): ConnectivitySnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return ConnectivitySnapshot(false, NetworkType.NONE, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return ConnectivitySnapshot(false, NetworkType.NONE, false)
            val caps = cm.getNetworkCapabilities(network)
                ?: return ConnectivitySnapshot(false, NetworkType.NONE, false)
            val connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!connected) return ConnectivitySnapshot(false, NetworkType.NONE, false)

            val vpnActive = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            var effectiveCaps = caps
            if (vpnActive && !hasPhysicalTransport(caps)) {
                @Suppress("DEPRECATION")
                val underlyingCaps = cm.allNetworks
                    .asSequence()
                    .mapNotNull { cm.getNetworkCapabilities(it) }
                    .filter {
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                                hasPhysicalTransport(it)
                    }
                    .sortedWith(
                        compareBy<NetworkCapabilities>(
                            { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) },
                            { transportPriority(it) }
                        )
                    )
                    .firstOrNull()
                if (underlyingCaps != null) {
                    effectiveCaps = underlyingCaps
                }
            }

            val type = resolvePhysicalType(effectiveCaps)
            val metered = !effectiveCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            return ConnectivitySnapshot(true, type, metered, vpnActive)
        } else {
            @Suppress("DEPRECATION")
            val info = cm.activeNetworkInfo ?: return ConnectivitySnapshot(false, NetworkType.NONE, false)
            @Suppress("DEPRECATION")
            val type = when (info.type) {
                ConnectivityManager.TYPE_WIFI -> NetworkType.WIFI
                ConnectivityManager.TYPE_MOBILE -> NetworkType.CELLULAR
                ConnectivityManager.TYPE_ETHERNET -> NetworkType.ETHERNET
                else -> NetworkType.OTHER
            }
            @Suppress("DEPRECATION")
            return ConnectivitySnapshot(info.isConnected, type, cm.isActiveNetworkMetered)
        }
    }

    private fun hasPhysicalTransport(caps: NetworkCapabilities): Boolean =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)

    private fun resolvePhysicalType(caps: NetworkCapabilities): NetworkType = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkType.WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkType.ETHERNET
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkType.CELLULAR
        else -> NetworkType.OTHER
    }

    private fun transportPriority(caps: NetworkCapabilities): Int = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
        else -> 3
    }

    fun observe(): Flow<ConnectivitySnapshot> = callbackFlow {
        trySend(current())
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            close()
            return@callbackFlow
        }
        var lastVpnActive = current().isVpnActive
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                CachingDns.clear()
                val snap = current()
                lastVpnActive = snap.isVpnActive
                trySend(snap)
            }
            override fun onLost(network: Network) {
                CachingDns.clear()
                val snap = current()
                lastVpnActive = snap.isVpnActive
                trySend(snap)
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val snap = current()
                if (snap.isVpnActive != lastVpnActive) {
                    lastVpnActive = snap.isVpnActive
                    CachingDns.clear()
                }
                trySend(snap)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            cm.registerDefaultNetworkCallback(callback)
        } else {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
        }
        awaitClose { runCatching { cm.unregisterNetworkCallback(callback) } }
    }.distinctUntilChanged()

    fun isAllowedByPolicy(wifiOnlyEnabled: Boolean): Boolean {
        val snap = current()
        if (!snap.isConnected) return false
        return !wifiOnlyEnabled || snap.isWifi
    }

    fun isAllowed(wifiOnlyEnabled: Boolean): Boolean = isAllowedByPolicy(wifiOnlyEnabled)
}

data class ProbeMetadata(
    val finalUrl: String,
    val totalBytes: Long?,
    val mimeType: String?,
    val fileName: String,
    val supportsRange: Boolean,
    val validatorType: ValidatorType,
    val eTag: String?,
    val lastModified: String?,
    val category: FileCategory,
    val isChunked: Boolean = false
) {
    val isSegmentable: Boolean
        get() = supportsRange && (totalBytes ?: 0L) > 0L &&
                validatorType.allowsSegmentation &&
                !isChunked

    fun normalizedKey(host: String, path: String): String? {
        val size = totalBytes ?: return null
        val validator = eTag ?: lastModified ?: return null
        return "$host|$path|$size|$validator"
    }
}

@Singleton
class CapabilityProber @Inject constructor(
    @SegmentedHttpClient private val client: OkHttpClient,
    private val activeCalls: ActiveTransferRegistry
) {
    private enum class ProbeMethod { RANGE_GET, HEAD, PLAIN_GET }

    suspend fun probe(
        url: String,
        allowInsecureHttp: Boolean,
        extraHeaders: Map<String, String> = emptyMap(),
        downloadId: Long? = null,
        clientOverride: OkHttpClient? = null
    ): AppResult<ProbeMetadata> {
        val rangeGet = executeProbe(url, ProbeMethod.RANGE_GET, allowInsecureHttp, extraHeaders, downloadId, clientOverride)
        if (rangeGet is AppResult.Success) return rangeGet
        if (rangeGet is AppResult.Failure && shouldStopFallback(rangeGet.error, ProbeMethod.RANGE_GET)) return rangeGet

        val headResult = executeProbe(url, ProbeMethod.HEAD, allowInsecureHttp, extraHeaders, downloadId, clientOverride)
        if (headResult is AppResult.Success) return headResult
        if (headResult is AppResult.Failure && shouldStopFallback(headResult.error, ProbeMethod.HEAD)) return headResult

        return executeProbe(url, ProbeMethod.PLAIN_GET, allowInsecureHttp, extraHeaders, downloadId, clientOverride)
    }

    fun probeHeadLightweight(
        url: String,
        allowInsecureHttp: Boolean,
        extraHeaders: Map<String, String> = emptyMap(),
        clientOverride: OkHttpClient? = null
    ): Long? {
        val fastClient = (clientOverride ?: client).newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        val headReq = Request.Builder()
            .url(url)
            .head()
            .apply { applySafeExtraHeaders(this, extraHeaders) }
            .header("Accept-Encoding", "identity")
            .tag(AllowHttpTag::class.java, AllowHttpTag(allowInsecureHttp))
            .build()

        val fromHead = runCatching {
            fastClient.newCall(headReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseTotalBytes(resp.header("Content-Length"), resp.header("Content-Range"), resp.code)
                    ?.takeIf { it > 0L }
            }
        }.getOrNull()
        if (fromHead != null) return fromHead

        val rangeReq = Request.Builder()
            .url(url)
            .get()
            .apply { applySafeExtraHeaders(this, extraHeaders) }
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-0")
            .tag(AllowHttpTag::class.java, AllowHttpTag(allowInsecureHttp))
            .build()

        val rangeCall = fastClient.newCall(rangeReq)
        return runCatching {
            rangeCall.execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use null
                val total = parseTotalBytes(resp.header("Content-Length"), resp.header("Content-Range"), resp.code)
                    ?.takeIf { it > 0L }
                if (resp.code != 206 || (resp.body?.contentLength() ?: -1L) != 1L) {
                    runCatching { rangeCall.cancel() }
                }
                total
            }
        }.getOrNull()
    }

    private fun shouldStopFallback(error: AppError, method: ProbeMethod): Boolean {
        if (error.errorClass == ErrorClass.POLICY ||
            error.code == "probe_aborted" ||
            error.httpStatus == 404 ||
            error.httpStatus == 410
        ) {
            return true
        }
        // Presigned S3/GCS URLs are often signed only for GET and return 403 on HEAD.
        if (error.errorClass == ErrorClass.AUTH && method != ProbeMethod.HEAD) {
            return true
        }
        return false
    }

    private fun executeProbe(
        url: String,
        method: ProbeMethod,
        allowInsecureHttp: Boolean,
        extraHeaders: Map<String, String>,
        downloadId: Long?,
        clientOverride: OkHttpClient? = null
    ): AppResult<ProbeMetadata> {
        val builder = Request.Builder()
            .url(url)
            .apply { applySafeExtraHeaders(this, extraHeaders) }
            .header("Accept-Encoding", "identity")
            .tag(AllowHttpTag::class.java, AllowHttpTag(allowInsecureHttp))

        when (method) {
            ProbeMethod.RANGE_GET -> builder.get().header("Range", "bytes=0-0")
            ProbeMethod.HEAD -> builder.head()
            ProbeMethod.PLAIN_GET -> builder.get()
        }

        val call = (clientOverride ?: client).newCall(builder.build())
        if (downloadId != null) {
            activeCalls.register(downloadId, call)
        }

        return try {
            call.execute().use { resp ->
                if (call.isCanceled()) {
                    return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "probe_aborted", "Probe aborted"))
                }
                if (!resp.isSuccessful && resp.code != 206) {
                    return AppResult.Failure(mapHttpFailure(resp.code))
                }
                val finalUrl = resp.request.url.toString()
                val contentRange = resp.header("Content-Range")
                val acceptRanges = resp.header("Accept-Ranges")?.lowercase(Locale.US)
                val isChunked = resp.header("Transfer-Encoding")?.lowercase(Locale.US)?.contains("chunked") == true
                val contentEncoding = resp.header("Content-Encoding")?.trim()
                val isCompressed = !contentEncoding.isNullOrEmpty() &&
                        !contentEncoding.equals("identity", ignoreCase = true)

                val rangeStartsAtZero = contentRange?.trim()
                    ?.takeIf { it.startsWith("bytes", ignoreCase = true) }
                    ?.substring(5)
                    ?.trim()
                    ?.startsWith("0-") == true
                val honoursRange = resp.code == 206 &&
                        contentRange != null &&
                        (method != ProbeMethod.RANGE_GET || rangeStartsAtZero)
                val advertisesRange = acceptRanges == "bytes"
                val supportsRange = when (method) {
                    ProbeMethod.RANGE_GET -> honoursRange && !isChunked && !isCompressed
                    ProbeMethod.HEAD -> (honoursRange || advertisesRange) && !isChunked && !isCompressed
                    ProbeMethod.PLAIN_GET -> false
                }

                val totalBytes = parseTotalBytes(resp.header("Content-Length"), contentRange, resp.code)

                val rawETag = resp.header("ETag")?.trim()?.takeIf { it.isNotBlank() }
                val lastMod = resp.header("Last-Modified")?.trim()?.takeIf { it.isNotBlank() }
                val validatorType = when {
                    rawETag != null && !rawETag.startsWith("W/", ignoreCase = true) -> ValidatorType.STRONG_ETAG
                    rawETag != null -> ValidatorType.WEAK_ETAG
                    lastMod != null -> ValidatorType.LAST_MODIFIED
                    else -> ValidatorType.NONE
                }

                val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.US)
                val fileName = resolveFileName(resp.header("Content-Disposition"), finalUrl, mime)
                val category = classifyCategory(fileName, mime)

                RedactingLogger.d(
                    "Prober",
                    "Probe ${RedactingLogger.redactUrl(url)}: method=$method range=$supportsRange validator=$validatorType size=$totalBytes"
                )

                val metadata = ProbeMetadata(
                    finalUrl = finalUrl,
                    totalBytes = totalBytes,
                    mimeType = mime,
                    fileName = fileName,
                    supportsRange = supportsRange,
                    validatorType = validatorType,
                    eTag = rawETag,
                    lastModified = lastMod,
                    category = category,
                    isChunked = isChunked
                )

                // Avoid draining a potentially huge body if a server returned 200 OK or >1B to GET/Range-GET.
                val shouldCancelBody = method != ProbeMethod.HEAD &&
                        (resp.code != 206 || (resp.body?.contentLength() ?: -1L) != 1L)
                if (shouldCancelBody) {
                    runCatching { call.cancel() }
                }

                AppResult.Success(metadata)
            }
        } catch (e: CleartextPolicyException) {
            AppResult.Failure(AppError(ErrorClass.POLICY, "cleartext_blocked", e.message ?: "HTTP blocked"))
        } catch (e: Exception) {
            if (call.isCanceled()) {
                AppResult.Failure(AppError(ErrorClass.TRANSIENT, "probe_aborted", "Probe aborted"))
            } else {
                RedactingLogger.e("Prober", "Probe failed: ${e.javaClass.simpleName}")
                AppResult.Failure(AppError(ErrorClass.TRANSIENT, "probe_io", "Could not reach the server."))
            }
        } finally {
            if (downloadId != null) {
                activeCalls.unregister(downloadId, call)
            }
        }
    }

    private fun applySafeExtraHeaders(builder: Request.Builder, extraHeaders: Map<String, String>) {
        extraHeaders.forEach { (k, v) ->
            if (!k.equals("Range", ignoreCase = true) &&
                !k.equals("If-Range", ignoreCase = true) &&
                !k.equals("Accept-Encoding", ignoreCase = true) &&
                !k.equals("Connection", ignoreCase = true)
            ) {
                builder.header(k, v)
            }
        }
    }

    private fun parseTotalBytes(contentLength: String?, contentRange: String?, code: Int): Long? {
        if (contentRange != null) {
            val totalPart = contentRange.substringAfterLast('/', "").trim()
            if (totalPart.isNotEmpty() && totalPart != "*") {
                totalPart.toLongOrNull()?.takeIf { it >= 0 }?.let { return it }
            }
        }
        if (code != 206) {
            contentLength?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.let { return it }
        }
        return null
    }

    private fun resolveFileName(disposition: String?, url: String, mime: String?): String {
        SmartAutoRenamer.extractFromDisposition(disposition)?.let { raw ->
            return SmartAutoRenamer.repairName(raw, url, mime)
        }
        SmartAutoRenamer.extractFromUrlParams(url)?.let { fromParams ->
            return SmartAutoRenamer.repairName(fromParams, url, mime)
        }
        SmartAutoRenamer.inferFromUrl(url, extractUrlParams = false, mimeType = mime)?.let {
            return it
        }
        val ext = SmartAutoRenamer.extensionForMime(mime)?.let { ".$it" }.orEmpty()
        return FileNameSanitizer.sanitize("download$ext")
    }

    companion object {
        fun mapHttpFailure(code: Int): AppError = when (code) {
            401, 403 -> AppError(ErrorClass.AUTH, "http_$code", "This download needs a valid session.", code)
            404, 410 -> AppError(ErrorClass.PERMANENT, "http_$code", "The file is no longer available.", code)
            416 -> AppError(ErrorClass.PERMANENT, "http_416", "The server rejected the requested range.", code)
            408, 429, in 500..599 -> AppError(ErrorClass.TRANSIENT, "http_$code", "The server had a problem.", code)
            else -> AppError(ErrorClass.PERMANENT, "http_$code", "The server refused the request.", code)
        }

        fun classifyCategory(fileName: String, mimeType: String?): FileCategory {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
            val mime = mimeType?.lowercase(Locale.US).orEmpty()
            return when {
                ext == "apk" || mime == "application/vnd.android.package-archive" -> FileCategory.APK
                ext in setOf("mp4", "mkv", "avi", "mov", "webm", "flv", "ts", "m4v", "3gp") || mime.startsWith("video/") -> FileCategory.VIDEO
                ext in setOf("mp3", "aac", "ogg", "flac", "wav", "m4a", "opus") || mime.startsWith("audio/") -> FileCategory.AUDIO
                ext in setOf("jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "heic", "avif") || mime.startsWith("image/") -> FileCategory.IMAGE
                ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso") || mime.contains("zip") || mime.contains("compressed") || mime.contains("tar") -> FileCategory.ARCHIVE
                ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "rtf", "csv") || mime.startsWith("text/") || mime == "application/pdf" -> FileCategory.DOCUMENT
                else -> FileCategory.OTHER
            }
        }

        fun parseHostAndPath(rawUrl: String): Pair<String, String> {
            val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
            val host = uri?.host?.lowercase(Locale.US).orEmpty()
            val path = uri?.path?.takeIf { it.isNotBlank() } ?: "/"
            return host to path
        }
    }
}