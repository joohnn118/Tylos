package com.udm.browser

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.udm.R
import com.udm.common.AppDispatchers
import com.udm.network.OriginScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tylos Shield: zero-I/O, lock-free in-memory ad & tracker blocker designed for WebView's
 * background shouldInterceptRequest thread.
 */
@Singleton
class AdBlockEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: AppDispatchers
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val loadStarted = AtomicBoolean(false)
    private val blockedHostsRef = AtomicReference<Set<String>>(emptySet())
    private val allowlistRef = AtomicReference<Set<String>>(emptySet())

    @Volatile
    private var currentLevel: AdBlockLevel = AdBlockLevel.STANDARD

    @Volatile
    private var blockPopupsEnabled: Boolean = true

    private val aggressivePathMarkers = arrayOf(
        "/pagead/",
        "/adserver/",
        "/adservice/",
        "/doubleclick/",
        "/ads/js/",
        "/ad_banner",
        "/popunder",
        "gtag/js",
        "analytics.js",
        "fbevents.js",
        "prebid.js",
        "adsystem."
    )

    fun ensureLoadedAsync() {
        if (!loadStarted.compareAndSet(false, true)) return
        scope.launch {
            val loaded = HashSet<String>(512)
            runCatching {
                context.resources.openRawResource(R.raw.adblock_hosts).bufferedReader().useLines { lines ->
                    lines.forEach { raw ->
                        val line = raw.trim()
                        if (line.isEmpty() || line.startsWith('#')) return@forEach
                        val token = if (line.contains(' ') || line.contains('\t')) {
                            line.split(Regex("\\s+")).lastOrNull().orEmpty()
                        } else {
                            line
                        }
                        val host = token.lowercase(Locale.US).removePrefix("www.")
                        if (host.isNotEmpty() && host.contains('.') && host != "localhost") {
                            loaded.add(host)
                        }
                    }
                }
            }
            blockedHostsRef.set(loaded)
        }
    }

    fun updateConfig(
        level: AdBlockLevel,
        blockPopups: Boolean,
        allowlistedHosts: Set<String>
    ) {
        currentLevel = level
        blockPopupsEnabled = blockPopups
        val normalized = HashSet<String>(allowlistedHosts.size)
        allowlistedHosts.forEach { h ->
            val clean = normalizeHost(h)
            if (clean.isNotEmpty()) normalized.add(clean)
        }
        allowlistRef.set(normalized)
    }

    fun isSiteAllowlisted(pageHostOrUrl: String?): Boolean {
        val host = normalizeHost(pageHostOrUrl)
        if (host.isEmpty()) return false
        return matchesHostSet(host, allowlistRef.get())
    }

    fun shouldBlockRequest(
        request: WebResourceRequest,
        pageHostOrUrl: String?
    ): Boolean {
        val level = currentLevel
        if (level == AdBlockLevel.OFF) return false
        if (request.isForMainFrame) return false

        val allowlist = allowlistRef.get()
        val pageHost = if (allowlist.isNotEmpty() || level == AdBlockLevel.AGGRESSIVE) {
            normalizeHost(pageHostOrUrl)
        } else {
            ""
        }
        if (allowlist.isNotEmpty() && pageHost.isNotEmpty() && matchesHostSet(pageHost, allowlist)) {
            return false
        }

        val uri = request.url ?: return false
        val scheme = uri.scheme ?: return false
        if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
            return false
        }

        val reqHost = uri.host?.lowercase(Locale.US)?.removePrefix("www.").orEmpty()
        if (reqHost.isEmpty()) return false

        val blockSet = blockedHostsRef.get()
        if (blockSet.isNotEmpty() && matchesHostSet(reqHost, blockSet)) {
            return true
        }

        if (level == AdBlockLevel.AGGRESSIVE) {
            val isThirdParty = pageHost.isNotEmpty() && !isSameRegistrableSuffix(reqHost, pageHost)
            if (isThirdParty) {
                val fullLower = uri.toString().lowercase(Locale.US)
                for (marker in aggressivePathMarkers) {
                    if (fullLower.contains(marker)) return true
                }
            }
        }
        return false
    }
    private val redirectTrapPathMarkers = arrayOf(
        "/popunder",
        "/pop.php",
        "/afu.php",
        "/adclick",
        "/adserver/",
        "/pagead/",
        "doubleclick.",
        "propellerads",
        "exoclick",
        "adsterra",
        "clickadu",
        "onclickalgo",
        "juicyads",
        "trafficjunky"
    )

    private val directFileExts = setOf(
        "mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "m3u8",
        "mp3", "m4a", "flac", "ogg", "opus", "wav", "aac",
        "zip", "rar", "7z", "tar", "gz", "xz", "iso",
        "apk", "apks", "xapk", "exe", "msi", "dmg", "deb", "torrent",
        "pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx"
    )
    fun shouldBlockRedirectTrap(
        targetUrl: String?,
        pageUrl: String?,
        isUserGesture: Boolean,
        isRedirect: Boolean,
        isPageAlreadyLoaded: Boolean,
        wasRecentUserInteraction: Boolean = false,
        isUserInitiatedNav: Boolean = false
    ): Boolean {
        if (currentLevel == AdBlockLevel.OFF && !blockPopupsEnabled) return false
        if (targetUrl.isNullOrBlank() || pageUrl.isNullOrBlank()) return false
        if (!(targetUrl.startsWith("http://", true) || targetUrl.startsWith("https://", true))) return false
        if (!(pageUrl.startsWith("http://", true) || pageUrl.startsWith("https://", true))) return false

        val pageHost = normalizeHost(pageUrl)
        if (pageHost.isNotEmpty() && matchesHostSet(pageHost, allowlistRef.get())) {
            return false
        }

        val targetDomain = OriginScope.registrableDomain(targetUrl) ?: return false
        val pageDomain = OriginScope.registrableDomain(pageUrl) ?: return false
        if (targetDomain == pageDomain) return false

        val targetHost = normalizeHost(targetUrl)
        if (targetHost.isEmpty()) return false
        if (currentLevel != AdBlockLevel.OFF && matchesHostSet(targetHost, blockedHostsRef.get())) {
            return true
        }
        val path = targetUrl.lowercase(Locale.US).substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('/', "").substringAfterLast('.', "")
        if (ext in directFileExts) return false

        val lowerUrl = targetUrl.lowercase(Locale.US)
        for (marker in redirectTrapPathMarkers) {
            if (lowerUrl.contains(marker)) return true
        }
        if (!blockPopupsEnabled) return false
        if (isUserGesture || wasRecentUserInteraction || isUserInitiatedNav) {
            return false
        }
        if (isPageAlreadyLoaded) {
            return true
        }
        return false
    }
    fun shouldBlockPopup(
        targetUrl: String?,
        pageHostOrUrl: String?,
        isUserGesture: Boolean
    ): Boolean {
        if (!blockPopupsEnabled) return false
        val pageHost = normalizeHost(pageHostOrUrl)
        if (pageHost.isNotEmpty() && matchesHostSet(pageHost, allowlistRef.get())) {
            return false
        }
        if (!isUserGesture) return true
        if (targetUrl.isNullOrBlank()) return false

        val targetHost = normalizeHost(targetUrl)
        if (targetHost.isEmpty()) return false
        if (matchesHostSet(targetHost, blockedHostsRef.get())) return true

        val lowerUrl = targetUrl.lowercase(Locale.US)
        for (marker in redirectTrapPathMarkers) {
            if (lowerUrl.contains(marker)) return true
        }
        return false
    }
    fun createBlockedResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "utf-8",
            200,
            "OK",
            NO_STORE_HEADERS,
            ByteArrayInputStream(EMPTY_BYTES)
        )

    private fun matchesHostSet(host: String, hostSet: Set<String>): Boolean {
        if (hostSet.isEmpty()) return false
        if (host in hostSet) return true
        var dot = host.indexOf('.')
        while (dot > 0 && dot < host.lastIndex) {
            val parent = host.substring(dot + 1)
            if (parent in hostSet) return true
            dot = host.indexOf('.', dot + 1)
        }
        return false
    }

    private fun isSameRegistrableSuffix(hostA: String, hostB: String): Boolean {
        if (hostA == hostB) return true
        return hostA.endsWith(".$hostB") || hostB.endsWith(".$hostA")
    }

    private companion object {
        val EMPTY_BYTES = ByteArray(0)
        val NO_STORE_HEADERS = mapOf("Cache-Control" to "no-store")
    }
}
