package com.udm.browser

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import com.udm.common.AppDispatchers
import com.udm.download.HlsPlaylist
import com.udm.download.HlsPlaylistParser
import com.udm.network.AllowHttpTag
import com.udm.storage.FileNameSanitizer
import com.udm.storage.SmartAutoRenamer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

enum class MediaKind {
    VIDEO,
    AUDIO,
    HLS_STREAM
}
data class GrabbedHlsVariant(
    val url: String,
    val qualityLabel: String,
    val bandwidth: Long,
    val height: Int? = null,
    val estimatedBytes: Long? = null,
    val extension: String = "ts",
    val suggestedTitle: String
)

data class GrabbedMedia(
    val id: String,
    val url: String,
    val title: String,
    val pageUrl: String?,
    val referer: String?,
    val userAgent: String?,
    val cookie: String?,
    val kind: MediaKind,
    val extension: String,
    val mimeType: String? = null,
    val contentLength: Long? = null,
    val qualityLabel: String? = null,
    val artworkUrl: String? = null,
    val isProbed: Boolean = false,
    val detectedAt: Long = System.currentTimeMillis(),
    val hlsVariants: List<GrabbedHlsVariant> = emptyList(),
    val selectedVariantUrl: String? = null,
    val consolidatedTsCount: Int = 0,
    val durationSec: Double? = null
) {
    val activeHlsVariant: GrabbedHlsVariant?
        get() = hlsVariants.firstOrNull { it.url == selectedVariantUrl } ?: hlsVariants.firstOrNull()

    fun resolvedForDownload(overrideVariantUrl: String? = null): GrabbedMedia {
        val chosen = hlsVariants.firstOrNull { it.url == (overrideVariantUrl ?: selectedVariantUrl) }
            ?: hlsVariants.firstOrNull()
            ?: return this
        return copy(
            url = chosen.url,
            title = chosen.suggestedTitle,
            extension = chosen.extension,
            qualityLabel = chosen.qualityLabel,
            contentLength = chosen.estimatedBytes ?: contentLength,
            selectedVariantUrl = chosen.url
        )
    }
}
@Singleton
class MediaGrabber @Inject constructor(
    private val httpClient: OkHttpClient,
    private val dispatchers: AppDispatchers
) : BrowserRequestObserver {

    companion object {
        private const val MAX_ITEMS_PER_TAB = 35
        private const val MIN_DIRECT_MEDIA_BYTES = 16L * 1024L

        private val VIDEO_EXTS = setOf("mp4", "webm", "mkv", "mov", "m4v", "flv", "3gp", "avi")
        private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
        private val IGNORED_CHUNK_EXTS = setOf(
            "ts", "m4s", "cmfv", "cmfa", "vtt", "srt",
            "png", "jpg", "jpeg", "webp", "gif", "svg",
            "css", "js", "woff", "woff2"
        )

        /**
         * Scans media elements and collects prioritized non-SVG cover artwork candidates.
         */
        const val DOM_SCAN_JS = """
            (function() {
                var urls = [];
                var artworks = [];
                function isHttp(u) {
                    return u && typeof u === 'string' && (u.indexOf('http://') === 0 || u.indexOf('https://') === 0);
                }
                function isUsableArt(u) {
                    if (!isHttp(u)) return false;
                    var lo = u.toLowerCase();
                    if (lo.indexOf('.svg') !== -1 || lo.indexOf('/assets/images/') !== -1 || lo.indexOf('sprite') !== -1) {
                        return false;
                    }
                    return true;
                }
                function pushUrl(u) {
                    if (isHttp(u) && urls.indexOf(u) === -1) urls.push(u);
                }
                function pushArt(u) {
                    if (isUsableArt(u) && artworks.indexOf(u) === -1) artworks.push(u);
                }
                var els = document.querySelectorAll('video, audio, source');
                Array.prototype.forEach.call(els, function(el) {
                    pushUrl(el.currentSrc);
                    pushUrl(el.src);
                    if (el.getAttribute) pushUrl(el.getAttribute('src'));
                });

                try {
                    if (window.performance && window.performance.getEntriesByType) {
                        var perf = window.performance.getEntriesByType('resource');
                        for (var p = perf.length - 1; p >= 0; p--) {
                            var pname = perf[p] && perf[p].name;
                            if (isHttp(pname)) {
                                var lp = pname.toLowerCase();
                                if (lp.indexOf('.m3u8') !== -1 || lp.indexOf('.mp4') !== -1 || lp.indexOf('.mp3') !== -1 ||
                                    lp.indexOf('.m4a') !== -1 || lp.indexOf('.webm') !== -1 || lp.indexOf('.ogg') !== -1 ||
                                    lp.indexOf('.opus') !== -1 || lp.indexOf('.aac') !== -1 || lp.indexOf('.flac') !== -1 ||
                                    lp.indexOf('.wav') !== -1 || lp.indexOf('.mkv') !== -1 || lp.indexOf('mime=video') !== -1 ||
                                    lp.indexOf('mime=audio') !== -1 || lp.indexOf('hls_') !== -1 || lp.indexOf('/hls/') !== -1) {
                                    pushUrl(pname);
                                }
                            }
                        }
                    }
                } catch (e) {}
                var trackTitle = '';
                try {
                    var ms = navigator.mediaSession && navigator.mediaSession.metadata;
                    if (ms) {
                        if (ms.title) {
                            trackTitle = ms.artist ? (ms.artist + ' - ' + ms.title) : ms.title;
                        }
                        if (ms.artwork && ms.artwork.length) {
                            var msItems = [];
                            Array.prototype.forEach.call(ms.artwork, function(a) {
                                if (a && isUsableArt(a.src)) {
                                    var area = 0;
                                    if (a.sizes) {
                                        var parts = String(a.sizes).toLowerCase().split('x');
                                        area = (parseInt(parts[0], 10) || 0) * (parseInt(parts[1], 10) || 0);
                                    }
                                    msItems.push({ u: a.src, s: area });
                                }
                            });
                            msItems.sort(function(a, b) { return b.s - a.s; });
                            msItems.forEach(function(it) { pushArt(it.u); });
                        }
                    }
                } catch (e) {}

                var scored = [];
                try {
                    var bgNodes = document.querySelectorAll('[style*="url("], [class*="artwork"], [class*="Artwork"], [class*="cover"], [class*="Cover"]');
                    Array.prototype.forEach.call(bgNodes, function(node) {
                        var st = (node.style && (node.style.backgroundImage || node.style.background)) || '';
                        if (st.indexOf('http') === -1 && window.getComputedStyle) {
                            st = window.getComputedStyle(node).backgroundImage || '';
                        }
                        var m = st.match(/url\(["']?(https?:\/\/[^"')]+)["']?\)/i);
                        if (m && isUsableArt(m[1])) {
                            var rect = node.getBoundingClientRect ? node.getBoundingClientRect() : { width: 0, height: 0 };
                            var score = (rect.width || 0) * (rect.height || 0);
                            var lo = m[1].toLowerCase();
                            if (lo.indexOf('artworks-') !== -1 || lo.indexOf('artwork') !== -1 || lo.indexOf('cover') !== -1 || lo.indexOf('album') !== -1) {
                                score += 600000;
                            }
                            if (lo.indexOf('avatar') !== -1 || lo.indexOf('logo') !== -1 || lo.indexOf('icon') !== -1) {
                                score -= 500000;
                            }
                            scored.push({ u: m[1], s: score });
                        }
                    });
                } catch (e) {}

                try {
                    var imgs = document.querySelectorAll('img');
                    Array.prototype.forEach.call(imgs, function(img) {
                        var src = img.currentSrc || img.src || '';
                        if (!isUsableArt(src)) return;
                        var w = img.naturalWidth || img.width || 0;
                        var h = img.naturalHeight || img.height || 0;
                        if (w >= 120 && h >= 120) {
                            var score = w * h;
                            var lo = src.toLowerCase();
                            if (lo.indexOf('artworks-') !== -1 || lo.indexOf('artwork') !== -1 || lo.indexOf('cover') !== -1 || lo.indexOf('album') !== -1) {
                                score += 600000;
                            }
                            if (lo.indexOf('logo') !== -1 || lo.indexOf('avatar') !== -1 || lo.indexOf('icon') !== -1) {
                                score -= 500000;
                            }
                            scored.push({ u: src, s: score });
                        }
                    });
                } catch (e) {}

                scored.sort(function(a, b) { return b.s - a.s; });
                scored.forEach(function(it) { pushArt(it.u); });

                var selectors = [
                    'meta[property="og:image:secure_url"]',
                    'meta[property="og:image"]',
                    'meta[name="twitter:image"]',
                    'meta[name="twitter:image:src"]',
                    'link[rel="image_src"]'
                ];
                selectors.forEach(function(sel) {
                    var node = document.querySelector(sel);
                    if (node) {
                        var v = node.getAttribute('content') || node.getAttribute('href') || '';
                        pushArt(v);
                    }
                });
                return JSON.stringify({
                    urls: urls.slice(0, 35),
                    artwork: artworks.length ? artworks[0] : '',
                    artworks: artworks.slice(0, 6),
                    title: trackTitle
                });
            })();
        """
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val json = Json { ignoreUnknownKeys = true }

    private val _mediaByTab = MutableStateFlow(mapOf("" to emptyList<GrabbedMedia>()) - "")
    val mediaByTab = _mediaByTab.asStateFlow()

    private val _isProbing = MutableStateFlow(false)
    val isProbing = _isProbing.asStateFlow()
    private val probingIds = ConcurrentHashMap.newKeySet<String>()
    private val tabArtworkUrls = ConcurrentHashMap<String, String>()
    private val tabArtworkCandidates = ConcurrentHashMap<String, List<String>>()
    private val tabTrackTitles = ConcurrentHashMap<String, String>()
    private val tabTsChunksByHost = ConcurrentHashMap<String, MutableSet<String>>()

    fun latestArtworkForTab(tabKey: String): String? = tabArtworkUrls[tabKey]
    fun latestArtworksForTab(tabKey: String): List<String> = tabArtworkCandidates[tabKey].orEmpty()
    fun latestTitleForTab(tabKey: String): String? = tabTrackTitles[tabKey]

    fun selectHlsVariant(tabKey: String, itemId: String, variantUrl: String) {
        _mediaByTab.update { map ->
            val current = map[tabKey] ?: return@update map
            val idx = current.indexOfFirst { it.id == itemId }
            if (idx < 0) return@update map
            val existing = current[idx]
            val variant = existing.hlsVariants.firstOrNull { it.url == variantUrl } ?: return@update map
            val updated = existing.copy(
                selectedVariantUrl = variant.url,
                title = variant.suggestedTitle,
                extension = variant.extension,
                qualityLabel = variant.qualityLabel,
                contentLength = variant.estimatedBytes ?: existing.contentLength
            )
            val next = current.toMutableList().apply { this[idx] = updated }
            map + (tabKey to next)
        }
    }

    override fun onResourceRequest(tabKey: String, pageUrl: String?, request: WebResourceRequest) {
        val url = request.url?.toString() ?: return
        if (isTsSegmentUrl(url)) {
            recordTsSegment(tabKey, url)
            return
        }
        val match = classifyMediaUrl(url, request.requestHeaders["Accept"]) ?: return
        if (match.kind == MediaKind.HLS_STREAM && isChildOfExistingMaster(tabKey, url)) {
            return
        }
        val headers = request.requestHeaders
        val ua = headers["User-Agent"] ?: headers["user-agent"]
        val referer = headers["Referer"] ?: headers["referer"] ?: pageUrl
        val cookie = captureFrozenCookie(url, pageUrl)
        val item = GrabbedMedia(
            id = canonicalMediaId(url),
            url = url,
            title = inferSuggestedTitle(
                url = url,
                pageTitle = tabTrackTitles[tabKey],
                ext = match.extension,
                kind = match.kind
            ),
            pageUrl = pageUrl,
            referer = referer,
            userAgent = ua,
            cookie = cookie,
            kind = match.kind,
            extension = match.extension,
            mimeType = match.mimeType,
            qualityLabel = if (match.kind == MediaKind.HLS_STREAM) "HLS" else null,
            artworkUrl = tabArtworkUrls[tabKey]
        )
        addOrUpdateItem(tabKey, item)
    }

    fun onDomScanResult(
        tabKey: String,
        pageUrl: String?,
        pageTitle: String?,
        rawEvalResult: String?,
        userAgent: String?
    ) {
        if (rawEvalResult.isNullOrBlank() || rawEvalResult == "null") return
        val unquoted = runCatching { json.decodeFromString<String>(rawEvalResult) }
            .getOrElse { rawEvalResult.trim().removeSurrounding("\"") }

        val parsedObj = runCatching { json.parseToJsonElement(unquoted).jsonObject }.getOrNull()
        val urls = parsedObj?.get("urls")
            ?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?: emptyList()

        val candidateList = parsedObj?.get("artworks")
            ?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
            ?.filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .orEmpty()

        val artwork = candidateList.firstOrNull()
            ?: parsedObj?.get("artwork")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }

        val liveTitle = parsedObj?.get("title")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        if (liveTitle != null) {
            tabTrackTitles[tabKey] = liveTitle
        }
        if (candidateList.isNotEmpty()) {
            tabArtworkCandidates[tabKey] = candidateList
        } else if (artwork != null) {
            tabArtworkCandidates[tabKey] = listOf(artwork)
        }
        if (artwork != null) {
            tabArtworkUrls[tabKey] = artwork
            _mediaByTab.update { map ->
                val list = map[tabKey] ?: return@update map
                val updated = list.map { existing -> existing.copy(artworkUrl = artwork) }
                map + (tabKey to updated)
            }
        }
        val effectiveTitle = liveTitle ?: pageTitle
        for (url in urls) {
            val match = classifyMediaUrl(url, acceptHeader = null) ?: continue
            val cookie = captureFrozenCookie(url, pageUrl)
            val item = GrabbedMedia(
                id = canonicalMediaId(url),
                url = url,
                title = inferSuggestedTitle(url, pageTitle = effectiveTitle, ext = match.extension, kind = match.kind),
                pageUrl = pageUrl,
                referer = pageUrl,
                userAgent = userAgent,
                cookie = cookie,
                kind = match.kind,
                extension = match.extension,
                mimeType = match.mimeType,
                qualityLabel = if (match.kind == MediaKind.HLS_STREAM) "HLS" else null,
                artworkUrl = artwork ?: tabArtworkUrls[tabKey]
            )
            addOrUpdateItem(tabKey, item)
        }
    }

    fun probeTabMedia(tabKey: String, pageTitle: String? = null) {
        val snapshot = _mediaByTab.value[tabKey].orEmpty()
        if (snapshot.isEmpty()) return

        scope.launch {
            _isProbing.value = true
            try {
                val effectivePageTitle = tabTrackTitles[tabKey] ?: pageTitle
                for (item in snapshot) {
                    if (item.isProbed) continue
                    val lockKey = "$tabKey|${item.id}"
                    if (!probingIds.add(lockKey)) continue
                    try {
                        if (item.kind == MediaKind.HLS_STREAM) {
                            probeHlsItem(tabKey, item, effectivePageTitle)
                        } else {
                            probeDirectItem(tabKey, item)
                        }
                    } finally {
                        probingIds.remove(lockKey)
                    }
                }
            } finally {
                _isProbing.value = false
            }
        }
    }
    fun prepareRescan(tabKey: String, currentPageUrl: String?) {
        tabArtworkUrls.remove(tabKey)
        tabArtworkCandidates.remove(tabKey)
        tabTrackTitles.remove(tabKey)
        val prefix = "$tabKey|"
        probingIds.removeIf { it.startsWith(prefix) }
        tabTsChunksByHost.keys.removeIf { it.startsWith(prefix) }
        val targetBase = currentPageUrl?.trim()?.substringBefore('#')?.takeIf { it.isNotBlank() }
        _mediaByTab.update { map ->
            val current = map[tabKey] ?: return@update map
            val refreshed = current
                .filter { item ->
                    if (targetBase == null || item.pageUrl.isNullOrBlank()) true
                    else item.pageUrl.trim().substringBefore('#') == targetBase
                }
                .map { it.copy(isProbed = false) }
            if (refreshed.isEmpty()) map - tabKey else map + (tabKey to refreshed)
        }
    }

    fun clearTab(tabKey: String) {
        tabArtworkUrls.remove(tabKey)
        tabArtworkCandidates.remove(tabKey)
        tabTrackTitles.remove(tabKey)
        val prefix = "$tabKey|"
        tabTsChunksByHost.keys.removeIf { it.startsWith(prefix) }
        _mediaByTab.update { it - tabKey }
    }
    fun clearAll() {
        tabArtworkUrls.clear()
        tabArtworkCandidates.clear()
        tabTrackTitles.clear()
        tabTsChunksByHost.clear()
        _mediaByTab.value = emptyMap()
    }
    private fun probeDirectItem(tabKey: String, item: GrabbedMedia) {
        val builder = Request.Builder()
            .url(item.url)
            .tag(AllowHttpTag::class.java, AllowHttpTag(true))
            .header("Range", "bytes=0-0")
        item.userAgent?.takeIf { it.isNotBlank() }?.let { builder.header("User-Agent", it) }
        item.referer?.takeIf { it.isNotBlank() }?.let { builder.header("Referer", it) }
        item.cookie?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }

        val probeResult = runCatching {
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use null
                val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.US)
                val length = parseLength(resp.header("Content-Length"), resp.header("Content-Range"), resp.code)
                val dispName = SmartAutoRenamer.extractFromDisposition(resp.header("Content-Disposition"))
                Triple(mime, length, dispName)
            }
        }.getOrNull()

        if (probeResult == null) {
            markProbed(tabKey, item.id)
            return
        }

        val (mime, length, dispName) = probeResult
        if (mime != null && (mime.startsWith("text/html") || mime.startsWith("image/") || mime.contains("json"))) {
            removeItem(tabKey, item.id)
            return
        }
        if (length != null && length in 1 until MIN_DIRECT_MEDIA_BYTES) {
            removeItem(tabKey, item.id)
            return
        }

        val ext = SmartAutoRenamer.extensionForMime(mime) ?: item.extension
        val improvedTitle = when {
            !dispName.isNullOrBlank() -> SmartAutoRenamer.repairName(dispName, item.url, mime)
            else -> item.title
        }
        val kind = when {
            HlsPlaylistParser.isHlsUrl(item.url, mime) -> MediaKind.HLS_STREAM
            mime?.startsWith("audio/") == true || ext in AUDIO_EXTS -> MediaKind.AUDIO
            else -> MediaKind.VIDEO
        }

        val updated = item.copy(
            title = improvedTitle,
            kind = kind,
            extension = ext,
            mimeType = mime ?: item.mimeType,
            contentLength = length ?: item.contentLength,
            artworkUrl = item.artworkUrl ?: tabArtworkUrls[tabKey],
            isProbed = true
        )
        addOrUpdateItem(tabKey, updated, replaceExisting = true)
    }
    private fun fetchHlsManifestText(url: String, item: GrabbedMedia): Pair<String, String>? {
        val builder = Request.Builder()
            .url(url)
            .tag(AllowHttpTag::class.java, AllowHttpTag(true))
        item.userAgent?.takeIf { it.isNotBlank() }?.let { builder.header("User-Agent", it) }
        item.referer?.takeIf { it.isNotBlank() }?.let { builder.header("Referer", it) }
        item.cookie?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }

        return runCatching {
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                if (bytes.size > 2 * 1024 * 1024) return@use null
                resp.request.url.toString() to bytes.toString(Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private fun probeSingleSegmentLength(segmentUrl: String, item: GrabbedMedia): Long? {
        val builder = Request.Builder()
            .url(segmentUrl)
            .head()
            .tag(AllowHttpTag::class.java, AllowHttpTag(true))
        item.userAgent?.takeIf { it.isNotBlank() }?.let { builder.header("User-Agent", it) }
        item.referer?.takeIf { it.isNotBlank() }?.let { builder.header("Referer", it) }
        item.cookie?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }
        return runCatching {
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseLength(resp.header("Content-Length"), resp.header("Content-Range"), resp.code)
            }
        }.getOrNull()
    }

    private fun probeHlsItem(tabKey: String, item: GrabbedMedia, pageTitle: String?) {
        if (isChildOfExistingMaster(tabKey, item.url, excludeId = item.id)) {
            removeItem(tabKey, item.id)
            return
        }

        val fetched = fetchHlsManifestText(item.url, item)
        if (fetched == null) {
            markProbed(tabKey, item.id)
            return
        }

        val (finalUrl, body) = fetched
        val playlist = HlsPlaylistParser.parse(finalUrl, body)
        if (playlist == null) {
            markProbed(tabKey, item.id)
            return
        }

        val resolvedArt = item.artworkUrl ?: tabArtworkUrls[tabKey]
        val host = normalizeHost(finalUrl)
        val observedTsCount = tabTsChunksByHost["$tabKey|$host"]?.size ?: 0

        when (playlist) {
            is HlsPlaylist.Master -> {
                val baseTitle = sanitizeStem(pageTitle?.takeIf { it.isNotBlank() } ?: item.title)
                val rawVariants = playlist.variants.take(8)
                if (rawVariants.isEmpty()) {
                    markProbed(tabKey, item.id)
                    return
                }

                // Fetch one child playlist lightly to know total duration & segment count for size estimation.
                val sampleMedia = rawVariants.lastOrNull()?.let { sample ->
                    fetchHlsManifestText(sample.url, item)?.let { (sampleFinalUrl, sampleBody) ->
                        HlsPlaylistParser.parse(sampleFinalUrl, sampleBody) as? HlsPlaylist.Media
                    }
                }
                val totalDurationSec = sampleMedia?.segments
                    ?.sumOf { it.durationSec }
                    ?.takeIf { it > 0.0 }
                val sampleSegCount = sampleMedia?.segments?.size ?: 0
                val sampleHasInitMap = !sampleMedia?.initMapUrl.isNullOrBlank()

                val builtVariants = rawVariants.map { variant ->
                    val qLabel = variant.qualityLabel
                    val codecsLower = variant.codecs?.lowercase(Locale.US).orEmpty()
                    val hasVideoCodec = codecsLower.contains("avc") ||
                            codecsLower.contains("hvc") ||
                            codecsLower.contains("hev") ||
                            codecsLower.contains("vp09") ||
                            codecsLower.contains("vp9") ||
                            codecsLower.contains("av01")
                    val isAudioVariant = variant.height == null && (
                            (!hasVideoCodec && (codecsLower.contains("mp4a") || codecsLower.contains("opus") || codecsLower.contains("mp3"))) ||
                                    hasAudioStreamHint(variant.url) ||
                                    hasAudioStreamHint(finalUrl)
                            )
                    val variantExt = when {
                        !isAudioVariant && sampleHasInitMap -> "mp4"
                        !isAudioVariant -> "ts"
                        codecsLower.contains("opus") || variant.url.contains("opus", true) -> "ogg"
                        codecsLower.contains("mp3") || variant.url.contains("mp3", true) -> "mp3"
                        else -> "m4a"
                    }
                    val estBytes = if (totalDurationSec != null && variant.effectiveBandwidth > 0L) {
                        ((variant.effectiveBandwidth.toDouble() / 8.0) * totalDurationSec)
                            .toLong()
                            .takeIf { it > 0L }
                    } else {
                        null
                    }
                    val variantTitle = FileNameSanitizer.sanitize("${baseTitle}_$qLabel.$variantExt")
                    GrabbedHlsVariant(
                        url = variant.url,
                        qualityLabel = qLabel,
                        bandwidth = variant.effectiveBandwidth,
                        height = variant.height,
                        estimatedBytes = estBytes,
                        extension = variantExt,
                        suggestedTitle = variantTitle
                    )
                }.distinctBy { it.url }

                val variantIds = builtVariants.mapTo(HashSet()) { canonicalMediaId(it.url) }
                val chosenVariant = builtVariants.firstOrNull { it.url == item.selectedVariantUrl }
                    ?: builtVariants.first()

                val updatedMaster = item.copy(
                    title = chosenVariant.suggestedTitle,
                    extension = chosenVariant.extension,
                    mimeType = "application/vnd.apple.mpegurl",
                    qualityLabel = chosenVariant.qualityLabel,
                    contentLength = chosenVariant.estimatedBytes ?: item.contentLength,
                    artworkUrl = resolvedArt,
                    isProbed = true,
                    hlsVariants = builtVariants,
                    selectedVariantUrl = chosenVariant.url,
                    consolidatedTsCount = maxOf(item.consolidatedTsCount, sampleSegCount, observedTsCount),
                    durationSec = totalDurationSec
                )

                _mediaByTab.update { map ->
                    val current = map[tabKey].orEmpty()
                    val deduplicated = current.filterNot { existing ->
                        existing.id != item.id && existing.id in variantIds
                    }
                    val idx = deduplicated.indexOfFirst { it.id == item.id }
                    val next = if (idx >= 0) {
                        deduplicated.toMutableList().apply { this[idx] = updatedMaster }
                    } else {
                        (listOf(updatedMaster) + deduplicated).take(MAX_ITEMS_PER_TAB)
                    }
                    map + (tabKey to next)
                }
            }
            is HlsPlaylist.Media -> {
                if (isChildOfExistingMaster(tabKey, finalUrl, excludeId = item.id)) {
                    removeItem(tabKey, item.id)
                    return
                }
                val firstSegUrl = playlist.segments.firstOrNull()?.url?.lowercase(Locale.US).orEmpty()
                val combinedHints = "$finalUrl ${playlist.initMapUrl.orEmpty()} $firstSegUrl".lowercase(Locale.US)
                val isAudioHint = hasAudioStreamHint(combinedHints)
                val ext = when {
                    combinedHints.contains(".mp3") || combinedHints.contains("hls_mp3") || combinedHints.contains("/mp3/") -> "mp3"
                    combinedHints.contains(".ogg") || combinedHints.contains("opus") -> "ogg"
                    !playlist.initMapUrl.isNullOrBlank() && isAudioHint -> "m4a"
                    !playlist.initMapUrl.isNullOrBlank() -> "mp4"
                    combinedHints.contains(".m4a") || combinedHints.contains("hls_aac") || combinedHints.contains("/aac/") -> "m4a"
                    combinedHints.contains(".aac") -> "aac"
                    isAudioHint -> "m4a"
                    else -> "ts"
                }
                val totalDurationSec = playlist.segments.sumOf { it.durationSec }.takeIf { it > 0.0 }
                val segCount = playlist.segments.size
                val estimatedBytes = if (segCount > 0) {
                    val sampleSeg = playlist.segments[segCount / 2]
                    probeSingleSegmentLength(sampleSeg.url, item)?.let { segBytes ->
                        (segBytes * segCount.toLong()).takeIf { it > 0L }
                    }
                } else {
                    null
                }
                val baseTitle = sanitizeStem(pageTitle?.takeIf { it.isNotBlank() } ?: item.title)
                val updated = item.copy(
                    title = FileNameSanitizer.sanitize("$baseTitle.$ext"),
                    extension = ext,
                    qualityLabel = item.qualityLabel ?: "HLS",
                    contentLength = estimatedBytes ?: item.contentLength,
                    artworkUrl = resolvedArt,
                    isProbed = true,
                    consolidatedTsCount = maxOf(item.consolidatedTsCount, segCount, observedTsCount),
                    durationSec = totalDurationSec
                )
                addOrUpdateItem(tabKey, updated, replaceExisting = true)
            }
        }
    }

    private fun isTsSegmentUrl(rawUrl: String): Boolean {
        val lower = rawUrl.lowercase(Locale.US)
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) return false
        val path = lower.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('/', "").substringAfterLast('.', "")
        return ext == "ts" || ext == "m4s" || ext == "cmfv" || ext == "cmfa"
    }

    private fun recordTsSegment(tabKey: String, segUrl: String) {
        val host = normalizeHost(segUrl)
        if (host.isBlank()) return
        val key = "$tabKey|$host"
        val set = tabTsChunksByHost.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }
        if (!set.add(canonicalMediaId(segUrl))) return
        val count = set.size
        _mediaByTab.update { map ->
            val current = map[tabKey] ?: return@update map
            var changed = false
            val updated = current.map { existing ->
                if (existing.kind == MediaKind.HLS_STREAM &&
                    normalizeHost(existing.url) == host &&
                    count > existing.consolidatedTsCount
                ) {
                    changed = true
                    existing.copy(consolidatedTsCount = count)
                } else {
                    existing
                }
            }
            if (changed) map + (tabKey to updated) else map
        }
    }

    private fun isChildOfExistingMaster(
        tabKey: String,
        candidateUrl: String,
        excludeId: String? = null
    ): Boolean {
        val targetId = canonicalMediaId(candidateUrl)
        val current = _mediaByTab.value[tabKey].orEmpty()
        return current.any { existing ->
            existing.id != excludeId &&
                    existing.hlsVariants.any { canonicalMediaId(it.url) == targetId }
        }
    }
    private fun hasAudioStreamHint(raw: String): Boolean {
        val lower = raw.lowercase(Locale.US)
        return lower.contains("sndcdn.com") ||
                lower.contains("soundcloud.com") ||
                lower.contains("hls_aac") ||
                lower.contains("hls_mp3") ||
                lower.contains("hls_opus") ||
                lower.contains("aac_") ||
                lower.contains("/aac/") ||
                lower.contains("/audio/") ||
                lower.contains("audio_only") ||
                lower.contains("audio-only") ||
                lower.contains(".m4a") ||
                lower.contains(".opus") ||
                lower.contains(".mp3")
    }
    private fun parseLength(contentLength: String?, contentRange: String?, code: Int): Long? {
        if (!contentRange.isNullOrBlank()) {
            val total = contentRange.substringAfterLast('/', "").trim()
            if (total.isNotEmpty() && total != "*") {
                total.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
            }
        }
        if (code != 206) {
            contentLength?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        }
        return null
    }

    private data class UrlMatch(
        val kind: MediaKind,
        val extension: String,
        val mimeType: String?
    )
    private fun classifyMediaUrl(rawUrl: String, acceptHeader: String?): UrlMatch? {
        val lower = rawUrl.lowercase(Locale.US)
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) return null

        val path = lower.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('/', "").substringAfterLast('.', "")
        if (ext in IGNORED_CHUNK_EXTS || ext == "html" || ext == "htm" || ext == "json" || ext == "xml" || ext == "ico") {
            return null
        }
        if (path.contains("/seg-") || path.contains("/chunk_") || path.contains("/frag-")) return null

        if (HlsPlaylistParser.isHlsUrl(rawUrl)) {
            return UrlMatch(MediaKind.HLS_STREAM, "ts", "application/vnd.apple.mpegurl")
        }
        if (ext in VIDEO_EXTS) {
            return UrlMatch(MediaKind.VIDEO, ext, "video/$ext")
        }
        if (ext in AUDIO_EXTS) {
            val mime = if (ext == "mp3") "audio/mpeg" else "audio/$ext"
            return UrlMatch(MediaKind.AUDIO, ext, mime)
        }

        if (lower.contains("mime=video") || lower.contains("mime%3dvideo")) {
            val guessedExt = if (lower.contains("webm")) "webm" else "mp4"
            return UrlMatch(MediaKind.VIDEO, guessedExt, "video/$guessedExt")
        }
        if (lower.contains("mime=audio") || lower.contains("mime%3daudio")) {
            val guessedExt = if (lower.contains("mp3") || lower.contains("mpeg")) "mp3" else "m4a"
            return UrlMatch(MediaKind.AUDIO, guessedExt, "audio/$guessedExt")
        }
        val accept = acceptHeader?.lowercase(Locale.US).orEmpty()
        if (accept.startsWith("video/") && !lower.contains(".js") && !lower.contains(".css")) {
            return UrlMatch(MediaKind.VIDEO, "mp4", "video/mp4")
        }
        return null
    }

    private fun inferSuggestedTitle(
        url: String,
        pageTitle: String?,
        ext: String,
        kind: MediaKind
    ): String {
        val inferred = SmartAutoRenamer.inferFromUrl(url, extractUrlParams = true)
        if (!inferred.isNullOrBlank() && !SmartAutoRenamer.isGenericName(inferred) && !inferred.endsWith(".m3u8", true)) {
            return inferred
        }
        val base = sanitizeStem(
            pageTitle?.takeIf { it.isNotBlank() }
                ?: normalizeHost(url).substringBefore('.').takeIf { it.isNotBlank() }
                ?: if (kind == MediaKind.AUDIO) "audio" else "video"
        )
        return FileNameSanitizer.sanitize("$base.$ext")
    }

    private fun sanitizeStem(raw: String): String {
        val clean = FileNameSanitizer.sanitize(raw)
        val dot = clean.lastIndexOf('.')
        val stem = if (dot > 0) clean.substring(0, dot) else clean
        return stem.take(48).trim('.', ' ', '_').ifBlank { "media" }
    }

    private fun canonicalMediaId(url: String): String = url.trim().substringBefore('#')
    private fun addOrUpdateItem(tabKey: String, item: GrabbedMedia, replaceExisting: Boolean = false) {
        _mediaByTab.update { map ->
            val current = map[tabKey].orEmpty()
            val idx = current.indexOfFirst { it.id == item.id }
            val next = when {
                idx >= 0 && !replaceExisting -> {
                    val existing = current[idx]
                    val pageChanged = !item.pageUrl.isNullOrBlank() && item.pageUrl != existing.pageUrl
                    val artUpdated = !item.artworkUrl.isNullOrBlank() && item.artworkUrl != existing.artworkUrl
                    if (!pageChanged && !artUpdated) return@update map
                    val merged = existing.copy(
                        pageUrl = item.pageUrl ?: existing.pageUrl,
                        artworkUrl = item.artworkUrl ?: existing.artworkUrl,
                        detectedAt = System.currentTimeMillis()
                    )
                    if (pageChanged) {
                        val list = current.toMutableList()
                        list.removeAt(idx)
                        (listOf(merged) + list).take(MAX_ITEMS_PER_TAB)
                    } else {
                        current.toMutableList().apply { this[idx] = merged }
                    }
                }
                idx >= 0 -> current.toMutableList().apply { this[idx] = item }
                else -> (listOf(item) + current).take(MAX_ITEMS_PER_TAB)
            }
            map + (tabKey to next)
        }
    }
    private fun markProbed(tabKey: String, itemId: String) {
        _mediaByTab.update { map ->
            val current = map[tabKey] ?: return@update map
            val idx = current.indexOfFirst { it.id == itemId }
            if (idx < 0) return@update map
            val updated = current.toMutableList().apply {
                this[idx] = this[idx].copy(isProbed = true)
            }
            map + (tabKey to updated)
        }
    }

    private fun removeItem(tabKey: String, itemId: String) {
        _mediaByTab.update { map ->
            val current = map[tabKey] ?: return@update map
            val filtered = current.filterNot { it.id == itemId }
            if (filtered.isEmpty()) map - tabKey else map + (tabKey to filtered)
        }
    }
}
