package com.udm.browser

import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import com.udm.common.BundleParceling
import com.udm.network.OriginScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.UUID

const val TYLOS_HOME_URL = "tylos://home"
const val BROWSER_DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
enum class BrowserSearchEngine(val label: String, val searchPrefix: String, val shortBadge: String) {
    GOOGLE("Google", "https://www.google.com/search?q=", "G"),
    BING("Bing", "https://www.bing.com/search?q=", "B"),
    BRAVE("Brave", "https://search.brave.com/search?q=", "Br"),
    DUCKDUCKGO("DuckDuckGo", "https://duckduckgo.com/?q=", "DDG"),
    STARTPAGE("Startpage", "https://www.startpage.com/sp/search?query=", "SP"),
    YANDEX("Yandex", "https://yandex.com/search/?text=", "Y");

    companion object {
        fun fromId(id: String): BrowserSearchEngine =
            entries.firstOrNull { it.name.equals(id, ignoreCase = true) } ?: GOOGLE
    }
}
enum class BrowserBarPosition {
    BOTTOM,
    TOP;

    companion object {
        fun fromId(id: String): BrowserBarPosition =
            entries.firstOrNull { it.name.equals(id, ignoreCase = true) } ?: BOTTOM
    }
}

enum class AdBlockLevel {
    OFF,
    STANDARD,
    AGGRESSIVE;

    companion object {
        fun fromId(id: String): AdBlockLevel =
            entries.firstOrNull { it.name.equals(id, ignoreCase = true) } ?: STANDARD
    }
}
enum class StartBgMode {
    GRADIENT,
    WALLPAPER,
    SOLID;
    companion object {
        fun fromId(id: String): StartBgMode =
            entries.firstOrNull { it.name.equals(id, ignoreCase = true) } ?: GRADIENT
    }
}
enum class StartGradientPreset {
    OCEANIC,
    INDIGO,
    EMERALD,
    AMETHYST,
    AMBER,
    TEAL,
    CRIMSON,
    AURORA,
    SUNSET,
    MIDNIGHT,
    CUSTOM;

    companion object {
        fun fromId(id: String): StartGradientPreset =
            entries.firstOrNull { it.name.equals(id, ignoreCase = true) } ?: OCEANIC
    }
}
@Serializable
data class SpeedDialItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String
)

data class MostVisitedSite(
    val host: String,
    val title: String,
    val url: String,
    val visitCount: Int
)

object SpeedDialCodec {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val defaultItems: List<SpeedDialItem> = listOf(
        SpeedDialItem(id = "sd_github", title = "GitHub", url = "https://github.com"),
        SpeedDialItem(id = "sd_wiki", title = "Wikipedia", url = "https://www.wikipedia.org"),
        SpeedDialItem(id = "sd_archive", title = "Archive", url = "https://archive.org"),
        SpeedDialItem(id = "sd_youtube", title = "YouTube", url = "https://m.youtube.com")
    )

    fun decode(raw: String): List<SpeedDialItem> {
        if (raw.isBlank()) return defaultItems
        return runCatching { json.decodeFromString<List<SpeedDialItem>>(raw) }
            .getOrDefault(defaultItems)
    }

    fun encode(items: List<SpeedDialItem>): String =
        runCatching { json.encodeToString(items) }.getOrDefault("[]")
}

data class BrowserTabUiState(
    val key: String = UUID.randomUUID().toString(),
    val dbId: Long = 0L,
    val title: String = "",
    val url: String = TYLOS_HOME_URL,
    val isDesktop: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val progress: Int = 100,
    val blockedCount: Int = 0,
    val redirectOriginUrl: String? = null,
    val savedWebViewBundle: Bundle? = null,
    val isReaderMode: Boolean = false,
    val renderGeneration: Int = 0
) {
    val isStartPage: Boolean
        get() = url.isBlank() || url == TYLOS_HOME_URL

    val displayHost: String
        get() = if (isStartPage) {
            ""
        } else {
            runCatching { Uri.parse(url).host.orEmpty() }
                .getOrDefault("")
                .removePrefix("www.")
                .lowercase(Locale.US)
        }
}

data class ClosedTabUndoRecord(
    val tab: BrowserTabUiState,
    val index: Int
)
data class FindInPageState(
    val isVisible: Boolean = false,
    val query: String = "",
    val activeMatchOrdinal: Int = 0,
    val numberOfMatches: Int = 0
)

data class BlockedRedirectNotice(
    val tabKey: String,
    val url: String,
    val host: String,
    val atMs: Long = System.currentTimeMillis()
)
data class InterceptedDownload(
    val url: String,
    val fileName: String,
    val userAgent: String?,
    val referer: String?,
    val originHost: String?,
    val cookie: String?,
    val isPrivate: Boolean,
    val originPageUrl: String? = null
)

data class BrowserSessionSnapshot(
    val originPageUrl: String?,
    val referer: String?,
    val userAgent: String?,
    val cookiesByUrl: Map<String, String> = emptyMap()
)

fun captureFrozenCookie(targetUrl: String, pageUrl: String? = null): String? {
    val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return null
    val direct = runCatching { cm.getCookie(targetUrl) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    if (direct != null) return direct
    if (!pageUrl.isNullOrBlank()) {
        val targetDomain = OriginScope.registrableDomain(targetUrl)
        val pageDomain = OriginScope.registrableDomain(pageUrl)
        if (targetDomain != null && targetDomain == pageDomain) {
            return runCatching { cm.getCookie(pageUrl) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
    return null
}
data class WebLongPressTarget(
    val linkUrl: String? = null,
    val imageUrl: String? = null,
    val title: String? = null
) {
    val primaryUrl: String
        get() = linkUrl ?: imageUrl.orEmpty()
}

enum class HarvestLinkKind {
    VIDEO,
    AUDIO,
    ARCHIVE,
    APK,
    DOCUMENT,
    IMAGE,
    OTHER
}
data class HarvestedPageLink(
    val url: String,
    val label: String,
    val extension: String,
    val kind: HarvestLinkKind,
    val isDirectFile: Boolean
)
/**
 * Extension point for future request sniffers (e.g., Smart Media Grabber).
 * Invoked from WebView's background network thread inside shouldInterceptRequest;
 * implementations must be non-blocking and thread-safe.
 */
fun interface BrowserRequestObserver {
    fun onResourceRequest(tabKey: String, pageUrl: String?, request: WebResourceRequest)
}

data class UnpackedTabState(
    val isActive: Boolean,
    val isDesktop: Boolean,
    val webViewBundle: Bundle?
)

fun packTabState(
    tab: BrowserTabUiState,
    isActive: Boolean,
    webView: WebView?
): ByteArray {
    val outer = Bundle().apply {
        putBoolean("active", isActive)
        putBoolean("desktop", tab.isDesktop)
    }
    if (!tab.isStartPage) {
        val wvBundle = Bundle()
        val saved = webView?.saveState(wvBundle)
        if (saved != null) {
            outer.putBundle("wv", wvBundle)
        } else if (tab.savedWebViewBundle != null) {
            outer.putBundle("wv", tab.savedWebViewBundle)
        }
    }
    return BundleParceling.marshall(outer)
}

fun unpackTabState(blob: ByteArray?): UnpackedTabState {
    if (blob == null || blob.isEmpty()) {
        return UnpackedTabState(isActive = false, isDesktop = false, webViewBundle = null)
    }
    val bundle = BundleParceling.unmarshall(blob)
    if (bundle != null && (bundle.containsKey("active") || bundle.containsKey("desktop") || bundle.containsKey("wv"))) {
        @Suppress("DEPRECATION")
        val wv = bundle.getBundle("wv")
        return UnpackedTabState(
            isActive = bundle.getBoolean("active", false),
            isDesktop = bundle.getBoolean("desktop", false),
            webViewBundle = wv
        )
    }
    val legacyMeta = blob.toString(Charsets.UTF_8)
    return UnpackedTabState(
        isActive = legacyMeta.contains("active=1"),
        isDesktop = legacyMeta.contains("desktop=1"),
        webViewBundle = null
    )
}

fun normalizeHost(rawUrlOrHost: String?): String {
    if (rawUrlOrHost.isNullOrBlank()) return ""
    val host = if (rawUrlOrHost.contains("://")) {
        runCatching { Uri.parse(rawUrlOrHost).host.orEmpty() }.getOrDefault("")
    } else {
        rawUrlOrHost
    }
    return host.trim().lowercase(Locale.US).removePrefix("www.")
}
