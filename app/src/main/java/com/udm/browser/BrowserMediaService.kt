package com.udm.browser

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.LruCache
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.udm.R
import com.udm.common.AppDispatchers
import com.udm.common.RedactingLogger
import com.udm.network.AllowHttpTag
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

data class BrowserMediaState(
    val tabKey: String,
    val title: String,
    val artist: String,
    val pageUrl: String,
    val isPlaying: Boolean,
    val isAudio: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val artworkUrl: String? = null,
    val artworkBitmap: Bitmap? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
)

object BrowserMediaBridge {
    const val JS_INTERFACE_NAME = "TylosMediaBridge"

    const val INSTALL_OBSERVER_JS = """
        (function() {
            if (window.__tylosMediaBridgeInstalled) {
                if (typeof window.__tylosScanExistingMedia === 'function') {
                    window.__tylosScanExistingMedia();
                }
                return;
            }
            window.__tylosMediaBridgeInstalled = true;
            window.__tylosInitialUrl = (location.href || '').split('#')[0];
            window.__tylosActiveMediaEl = null;
            var lastEmit = 0;
            var lastMetaSig = '';
            var burstTimer = null;
            var burstTicks = 0;

            function toAbsHttp(u) {
                if (!u || typeof u !== 'string') return '';
                try {
                    var resolved = new URL(u.trim(), location.href).href;
                    if (resolved.indexOf('http://') === 0 || resolved.indexOf('https://') === 0) {
                        var lo = resolved.toLowerCase();
                        if (lo.indexOf('.svg') === -1 && lo.indexOf('sprite') === -1) {
                            return resolved;
                        }
                    }
                } catch (e) {}
                return '';
            }

            function shouldClaim(el) {
                if (!el) return false;
                if (el.muted && el.tagName === 'VIDEO') return false;
                var cur = window.__tylosActiveMediaEl;
                if (!cur || cur === el || cur.paused || cur.ended) return true;
                var d = (isFinite(el.duration) && el.duration > 0) ? el.duration : 0;
                if (d > 0 && d < 2) return false;
                return !el.muted;
            }

            function emitState(isTimeUpdate) {
                try {
                    var el = window.__tylosActiveMediaEl;
                    if (!el) return;
                    if (el.muted && el.tagName === 'VIDEO') return;
                    var dur = (isFinite(el.duration) && el.duration > 0) ? el.duration : 0;
                    if (dur > 0 && dur < 2) return;

                    var cur = (isFinite(el.currentTime) && el.currentTime >= 0) ? el.currentTime : 0;
                    var isPlaying = !el.paused && !el.ended;
                    var title = '';
                    var artist = '';
                    var artwork = '';
                    var hasMsMeta = false;

                    try {
                        var ms = navigator.mediaSession && navigator.mediaSession.metadata;
                        if (ms) {
                            if (ms.title) {
                                title = ms.title;
                                hasMsMeta = true;
                            }
                            artist = ms.artist || ms.album || '';
                            if (ms.artwork && ms.artwork.length) {
                                var bestArea = -1;
                                for (var k = 0; k < ms.artwork.length; k++) {
                                    var a = ms.artwork[k];
                                    var absArt = a ? toAbsHttp(a.src) : '';
                                    if (absArt) {
                                        var area = 0;
                                        if (a.sizes) {
                                            var p = String(a.sizes).toLowerCase().split('x');
                                            area = (parseInt(p[0], 10) || 0) * (parseInt(p[1], 10) || 0);
                                        }
                                        if (area >= bestArea) {
                                            bestArea = area;
                                            artwork = absArt;
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e) {}

                    if (!artwork && el.getAttribute) {
                        artwork = toAbsHttp(el.getAttribute('poster') || '');
                    }

                    var curUrl = (location.href || '').split('#')[0];
                    if (!artwork && !hasMsMeta && el.tagName === 'VIDEO' && curUrl === window.__tylosInitialUrl) {
                        var og = document.querySelector('meta[property="og:image:secure_url"], meta[property="og:image"]');
                        if (og) {
                            artwork = toAbsHttp(og.getAttribute('content') || '');
                        }
                    }
                    if (!title) title = document.title || '';

                    var src = el.currentSrc || el.src || '';
                    var metaSig = title + '|' + artist + '|' + artwork + '|' + (isPlaying ? '1' : '0') + '|' + (el.ended ? '1' : '0') + '|' + src;
                    var now = Date.now();
                    if (isTimeUpdate && metaSig === lastMetaSig && (now - lastEmit) < 1000) return;
                    lastEmit = now;
                    lastMetaSig = metaSig;

                    var payload = JSON.stringify({
                        isPlaying: isPlaying,
                        ended: !!el.ended,
                        title: String(title).slice(0, 120),
                        artist: String(artist).slice(0, 80),
                        artworkUrl: String(artwork).slice(0, 512),
                        src: String(src).slice(0, 512),
                        pageUrl: String(curUrl).slice(0, 512),
                        hasMsMeta: hasMsMeta,
                        currentTime: cur,
                        duration: dur,
                        kind: (el.tagName === 'AUDIO') ? 'audio' : 'video'
                    });
                    if (window.TylosMediaBridge && window.TylosMediaBridge.onMediaState) {
                        window.TylosMediaBridge.onMediaState(payload);
                    }
                } catch (e) {}
            }

            function startMetadataBurst() {
                if (burstTimer) clearInterval(burstTimer);
                burstTicks = 0;
                burstTimer = setInterval(function() {
                    burstTicks++;
                    emitState(true);
                    if (burstTicks >= 8) {
                        clearInterval(burstTimer);
                        burstTimer = null;
                    }
                }, 400);
            }

            // Live hook on navigator.mediaSession.metadata so SPA cover & title changes emit immediately
            try {
                var msProto = window.MediaSession && window.MediaSession.prototype;
                var msDesc = msProto && Object.getOwnPropertyDescriptor(msProto, 'metadata');
                if (msDesc && msDesc.set && msDesc.configurable && !msProto.__tylosHooked) {
                    msProto.__tylosHooked = true;
                    Object.defineProperty(msProto, 'metadata', {
                        configurable: true,
                        enumerable: msDesc.enumerable,
                        get: function() { return msDesc.get ? msDesc.get.call(this) : null; },
                        set: function(v) {
                            var res = msDesc.set.call(this, v);
                            try { setTimeout(function() { emitState(false); }, 60); } catch (e) {}
                            return res;
                        }
                    });
                }
            } catch (e) {}

            function attachEl(el) {
                if (!el || el.__tylosAttached) return;
                el.__tylosAttached = true;
                var events = ['play', 'playing', 'pause', 'ended', 'loadedmetadata', 'durationchange', 'timeupdate', 'seeked'];
                for (var i = 0; i < events.length; i++) {
                    (function(ev) {
                        el.addEventListener(ev, function() {
                            if ((ev === 'play' || ev === 'playing') && shouldClaim(el)) {
                                window.__tylosActiveMediaEl = el;
                            }
                            if (el === window.__tylosActiveMediaEl) {
                                emitState(ev === 'timeupdate');
                                if (ev === 'play' || ev === 'playing' || ev === 'loadedmetadata') {
                                    startMetadataBurst();
                                }
                            }
                        }, false);
                    })(events[i]);
                }
            }

            window.__tylosScanExistingMedia = function() {
                try {
                    var list = document.querySelectorAll('audio, video');
                    for (var i = 0; i < list.length; i++) {
                        attachEl(list[i]);
                        if (!list[i].paused && !list[i].ended && shouldClaim(list[i])) {
                            window.__tylosActiveMediaEl = list[i];
                            emitState(false);
                            startMetadataBurst();
                        }
                    }
                } catch (e) {}
            };

            window.__tylosMediaCmd = function(cmd, val) {
                try {
                    var el = window.__tylosActiveMediaEl;
                    if (!el) return;
                    if (cmd === 'play') {
                        var pr = el.play();
                        if (pr && pr.catch) pr.catch(function() {});
                    } else if (cmd === 'pause' || cmd === 'stop') {
                        el.pause();
                    } else if (cmd === 'seekBy') {
                        var dur = (isFinite(el.duration) && el.duration > 0) ? el.duration : 1e9;
                        el.currentTime = Math.max(0, Math.min(dur, (el.currentTime || 0) + Number(val || 0)));
                        emitState(false);
                    } else if (cmd === 'seekTo') {
                        var d2 = (isFinite(el.duration) && el.duration > 0) ? el.duration : 1e9;
                        el.currentTime = Math.max(0, Math.min(d2, Number(val || 0)));
                        emitState(false);
                    }
                } catch (e) {}
            };

            document.addEventListener('play', function(e) {
                var t = e && e.target;
                if (t && (t.tagName === 'AUDIO' || t.tagName === 'VIDEO')) {
                    attachEl(t);
                    if (shouldClaim(t)) {
                        window.__tylosActiveMediaEl = t;
                        emitState(false);
                        startMetadataBurst();
                    }
                }
            }, true);

            try {
                var origPlay = HTMLMediaElement.prototype.play;
                if (origPlay) {
                    HTMLMediaElement.prototype.play = function() {
                        try {
                            attachEl(this);
                            if (shouldClaim(this)) {
                                window.__tylosActiveMediaEl = this;
                                startMetadataBurst();
                            }
                        } catch (e) {}
                        return origPlay.apply(this, arguments);
                    };
                }
            } catch (e) {}

            window.__tylosScanExistingMedia();
        })();
    """
}

class BrowserMediaJsBridge(
    private val tabKey: String,
    webView: WebView,
    private val controller: BrowserMediaController
) {
    private val webViewRef = WeakReference(webView)

    @JavascriptInterface
    fun onMediaState(rawJson: String?) {
        if (rawJson.isNullOrBlank() || rawJson.length > 4096) return
        val wv = webViewRef.get() ?: return
        controller.onJsMediaState(tabKey = tabKey, webView = wv, rawJson = rawJson)
    }
}

@Singleton
class BrowserMediaController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mediaGrabber: MediaGrabber,
    private val httpClient: OkHttpClient,
    private val dispatchers: AppDispatchers
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val json = Json { ignoreUnknownKeys = true }

    private val _mediaState = MutableStateFlow<BrowserMediaState?>(null)
    val mediaState: StateFlow<BrowserMediaState?> = _mediaState.asStateFlow()

    @Volatile
    private var enabled: Boolean = true

    private var activeTabKey: String? = null
    private var activeWebViewRef: WeakReference<WebView>? = null
    private var lastMediaSrc: String = ""
    private var artworkJob: Job? = null
    private val artworkCache = LruCache<String, Bitmap>(8)
    private var serviceStarted: Boolean = false
    private var pendingEndedCleanup: Runnable? = null

    fun isMediaSessionActiveOrPlaying(): Boolean =
        _mediaState.value?.isPlaying == true || pendingEndedCleanup != null

    fun activeMediaTabKey(): String? =
        if (isMediaSessionActiveOrPlaying()) activeTabKey else null

    fun setEnabled(isEnabled: Boolean) {
        enabled = isEnabled
        if (!isEnabled) {
            stopAndClear(sendJsStop = false)
        }
    }
    fun installObserverIfEnabled(webView: WebView?) {
        if (!enabled || webView == null) return
        webView.evaluateJavascript(BrowserMediaBridge.INSTALL_OBSERVER_JS, null)
    }

    private fun cancelPendingEndedCleanup() {
        pendingEndedCleanup?.let { mainHandler.removeCallbacks(it) }
        pendingEndedCleanup = null
    }

    fun onJsMediaState(tabKey: String, webView: WebView, rawJson: String) {
        if (!enabled) return
        val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return
        val isPlaying = obj["isPlaying"]?.jsonPrimitive?.booleanOrNull ?: return
        val ended = obj["ended"]?.jsonPrimitive?.booleanOrNull ?: false
        val jsTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val jsArtist = obj["artist"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val jsArtwork = obj["artworkUrl"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val jsSrc = obj["src"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val jsPageUrl = obj["pageUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val hasMsMeta = obj["hasMsMeta"]?.jsonPrimitive?.booleanOrNull ?: false
        val currentSec = obj["currentTime"]?.jsonPrimitive?.doubleOrNull?.takeIf { it >= 0.0 } ?: 0.0
        val durationSec = obj["duration"]?.jsonPrimitive?.doubleOrNull?.takeIf { it > 0.0 } ?: 0.0
        val isAudio = obj["kind"]?.jsonPrimitive?.contentOrNull?.equals("audio", ignoreCase = true) ?: false

        mainHandler.post {
            if (!enabled) return@post
            if (activeTabKey != null && activeTabKey != tabKey && !isPlaying) {
                return@post
            }

            if (isPlaying) {
                cancelPendingEndedCleanup()
            } else if (ended) {
                if (activeTabKey == tabKey) {
                    val current = _mediaState.value
                    if (current != null && current.isPlaying) {
                        _mediaState.value = current.copy(isPlaying = false, updatedAtMs = System.currentTimeMillis())
                    }
                    cancelPendingEndedCleanup()
                    val cleanup = Runnable {
                        pendingEndedCleanup = null
                        val latest = _mediaState.value
                        if (activeTabKey == tabKey && (latest == null || !latest.isPlaying)) {
                            stopAndClear(sendJsStop = false)
                        }
                    }
                    pendingEndedCleanup = cleanup
                    mainHandler.postDelayed(cleanup, ENDED_GRACE_PERIOD_MS)
                }
                return@post
            }

            val pageUrl = jsPageUrl.ifBlank { webView.url.orEmpty() }
            val hostLabel = normalizeHost(pageUrl)
            val prev = _mediaState.value
            val trackChanged = prev != null && (
                    prev.tabKey != tabKey ||
                            (jsSrc.isNotBlank() && lastMediaSrc.isNotBlank() && jsSrc != lastMediaSrc) ||
                            (jsTitle.isNotBlank() && jsTitle != prev.title) ||
                            (pageUrl.isNotBlank() && prev.pageUrl.isNotBlank() && pageUrl != prev.pageUrl)
                    )
            if (jsSrc.isNotBlank()) {
                lastMediaSrc = jsSrc
            }

            val resolvedTitle = when {
                jsTitle.isNotBlank() -> jsTitle
                !webView.title.isNullOrBlank() -> webView.title.orEmpty()
                prev == null -> mediaGrabber.latestTitleForTab(tabKey)?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.browser_media_notif_fallback_title)
                else -> context.getString(R.string.browser_media_notif_fallback_title)
            }
            val resolvedArtist = jsArtist.ifBlank { hostLabel.ifBlank { "Tylos Browser" } }
            val resolvedArtworkUrl = when {
                jsArtwork != null -> jsArtwork
                hasMsMeta -> null
                trackChanged -> null
                prev != null -> prev.artworkUrl
                else -> null
            }

            val cachedBitmap = resolvedArtworkUrl?.let { artworkCache.get(it) }
                ?: if (resolvedArtworkUrl != null && prev?.artworkUrl == resolvedArtworkUrl) prev.artworkBitmap else null

            activeTabKey = tabKey
            activeWebViewRef = WeakReference(webView)

            val nextState = BrowserMediaState(
                tabKey = tabKey,
                title = resolvedTitle,
                artist = resolvedArtist,
                pageUrl = pageUrl,
                isPlaying = isPlaying,
                isAudio = isAudio,
                positionMs = (currentSec * 1000.0).roundToLong().coerceAtLeast(0L),
                durationMs = (durationSec * 1000.0).roundToLong().coerceAtLeast(0L),
                artworkUrl = resolvedArtworkUrl,
                artworkBitmap = cachedBitmap,
                updatedAtMs = System.currentTimeMillis()
            )
            _mediaState.value = nextState

            if (isPlaying || serviceStarted) {
                ensureServiceRunning()
            }

            if (resolvedArtworkUrl != null && cachedBitmap == null) {
                fetchArtworkAsync(
                    tabKey = tabKey,
                    artworkUrl = resolvedArtworkUrl,
                    referer = pageUrl.takeIf { it.isNotBlank() },
                    userAgent = webView.settings.userAgentString
                )
            }
        }
    }

    fun togglePlayPause() {
        if (_mediaState.value?.isPlaying == true) sendPause() else sendPlay()
    }

    fun handleNotificationAction(action: String) {
        when (action) {
            BrowserMediaService.ACTION_PLAY -> sendPlay()
            BrowserMediaService.ACTION_PAUSE -> sendPause()
            BrowserMediaService.ACTION_TOGGLE -> togglePlayPause()
            BrowserMediaService.ACTION_REW -> sendSeekBy(-10.0)
            BrowserMediaService.ACTION_FF -> sendSeekBy(10.0)
            BrowserMediaService.ACTION_CLOSE -> stopAndClear(sendJsStop = true)
        }
    }

    fun sendPlay() {
        mainHandler.post {
            cancelPendingEndedCleanup()
            activeWebViewRef?.get()?.evaluateJavascript("window.__tylosMediaCmd && window.__tylosMediaCmd('play');", null)
        }
    }

    fun sendPause() {
        mainHandler.post {
            activeWebViewRef?.get()?.evaluateJavascript("window.__tylosMediaCmd && window.__tylosMediaCmd('pause');", null)
        }
    }

    fun sendSeekBy(deltaSeconds: Double) {
        mainHandler.post {
            activeWebViewRef?.get()?.evaluateJavascript(
                "window.__tylosMediaCmd && window.__tylosMediaCmd('seekBy', $deltaSeconds);",
                null
            )
        }
    }

    fun sendSeekTo(targetSeconds: Double) {
        mainHandler.post {
            activeWebViewRef?.get()?.evaluateJavascript(
                "window.__tylosMediaCmd && window.__tylosMediaCmd('seekTo', $targetSeconds);",
                null
            )
        }
    }

    fun onTabNavigated(tabKey: String) {
        if (activeTabKey == tabKey) {
            stopAndClear(sendJsStop = false)
        }
    }

    fun onTabClosed(tabKey: String) {
        if (activeTabKey == tabKey) {
            stopAndClear(sendJsStop = true)
        }
    }

    fun stopAndClear(sendJsStop: Boolean = true) {
        mainHandler.post {
            cancelPendingEndedCleanup()
            if (sendJsStop) {
                runCatching {
                    activeWebViewRef?.get()?.evaluateJavascript(
                        "window.__tylosMediaCmd && window.__tylosMediaCmd('stop');",
                        null
                    )
                }
            }
            artworkJob?.cancel()
            artworkJob = null
            activeTabKey = null
            activeWebViewRef = null
            lastMediaSrc = ""
            _mediaState.value = null
            if (serviceStarted) {
                serviceStarted = false
                runCatching {
                    context.stopService(Intent(context, BrowserMediaService::class.java))
                }
            }
        }
    }

    internal fun onServiceDestroyed() {
        serviceStarted = false
    }

    private fun ensureServiceRunning() {
        if (serviceStarted) return
        val intent = Intent(context, BrowserMediaService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
            serviceStarted = true
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                RedactingLogger.w(TAG, "Media FGS start blocked in background")
            } else {
                RedactingLogger.w(TAG, "Media FGS start failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun fetchArtworkAsync(
        tabKey: String,
        artworkUrl: String,
        referer: String?,
        userAgent: String?
    ) {
        artworkJob?.cancel()
        artworkJob = scope.launch {
            val bmp = runCatching {
                val builder = Request.Builder()
                    .url(artworkUrl)
                    .tag(AllowHttpTag::class.java, AllowHttpTag(true))
                if (!referer.isNullOrBlank()) builder.header("Referer", referer)
                if (!userAgent.isNullOrBlank()) builder.header("User-Agent", userAgent)
                httpClient.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return@use null
                    decodeScaledArtwork(bytes, maxDim = 256)
                }
            }.getOrNull() ?: return@launch

            mainHandler.post {
                artworkCache.put(artworkUrl, bmp)
                val cur = _mediaState.value ?: return@post
                if (cur.tabKey == tabKey && cur.artworkUrl == artworkUrl) {
                    _mediaState.value = cur.copy(artworkBitmap = bmp)
                }
            }
        }
    }

    private fun decodeScaledArtwork(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW < 16 || rawH < 16) return null
        var sample = 1
        while ((rawW / sample) > maxDim * 2 || (rawH / sample) > maxDim * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val largest = max(decoded.width, decoded.height)
        return if (largest > maxDim) {
            val scale = maxDim.toFloat() / largest.toFloat()
            val tw = (decoded.width * scale).toInt().coerceAtLeast(16)
            val th = (decoded.height * scale).toInt().coerceAtLeast(16)
            Bitmap.createScaledBitmap(decoded, tw, th, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
    }

    private companion object {
        const val TAG = "BrowserMediaCtrl"
        const val ENDED_GRACE_PERIOD_MS = 4_500L
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface BrowserMediaEntryPoint {
    fun browserMediaController(): BrowserMediaController
}

class BrowserMediaActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.getStringExtra(BrowserMediaService.EXTRA_MEDIA_CMD) ?: return
        val ep = EntryPointAccessors.fromApplication(
            context.applicationContext,
            BrowserMediaEntryPoint::class.java
        )
        ep.browserMediaController().handleNotificationAction(action)
    }
}

class BrowserMediaService : Service() {

    companion object {
        const val CHANNEL_ID = "tylos_browser_media"
        const val NOTIFICATION_ID = 0x5588
        const val ACTION_COMMAND = "com.udm.ACTION_BROWSER_MEDIA_CMD"
        const val EXTRA_MEDIA_CMD = "media_cmd"

        const val ACTION_PLAY = "PLAY"
        const val ACTION_PAUSE = "PAUSE"
        const val ACTION_TOGGLE = "TOGGLE"
        const val ACTION_REW = "REW"
        const val ACTION_FF = "FF"
        const val ACTION_CLOSE = "CLOSE"

        private const val PAUSE_DETACH_GRACE_MS = 4_000L
    }

    private lateinit var controller: BrowserMediaController
    private var mediaSession: MediaSession? = null
    private var serviceScope: CoroutineScope? = null
    private var stateJob: Job? = null
    private var pendingDetachJob: Job? = null
    private var isForegroundNow = false

    private var lastNotifKey: String = ""
    private var lastNotifPosMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        controller = EntryPointAccessors.fromApplication(
            applicationContext,
            BrowserMediaEntryPoint::class.java
        ).browserMediaController()
        ensureChannel()
        setupMediaSession()
        serviceScope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val initial = controller.mediaState.value
        if (initial == null) {
            promoteToForeground(buildEmptyNotification())
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isForegroundNow = false
            stopSelf(startId)
            return START_NOT_STICKY
        }

        promoteToForeground(buildNotification(initial))
        applyState(initial, forceNotify = true)

        if (stateJob?.isActive != true) {
            stateJob = serviceScope?.let { cs ->
                controller.mediaState
                    .onEach { next ->
                        if (next == null) {
                            pendingDetachJob?.cancel()
                            mediaSession?.isActive = false
                            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                            isForegroundNow = false
                            cancelNotification()
                            stopSelf()
                        } else {
                            applyState(next, forceNotify = false)
                        }
                    }
                    .launchIn(cs)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        controller.stopAndClear(sendJsStop = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        pendingDetachJob?.cancel()
        stateJob?.cancel()
        serviceScope?.cancel()
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
        controller.onServiceDestroyed()
        cancelNotification()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setupMediaSession() {
        val session = MediaSession(this, "TylosBrowserMedia")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                controller.sendPlay()
            }

            override fun onPause() {
                controller.sendPause()
            }

            override fun onStop() {
                controller.stopAndClear(sendJsStop = true)
            }

            override fun onRewind() {
                controller.sendSeekBy(-10.0)
            }

            override fun onFastForward() {
                controller.sendSeekBy(10.0)
            }

            override fun onSeekTo(pos: Long) {
                controller.sendSeekTo((pos / 1000.0).coerceAtLeast(0.0))
            }
        })
        mediaSession = session
    }

    private fun applyState(state: BrowserMediaState, forceNotify: Boolean) {
        val session = mediaSession ?: return
        session.isActive = true

        val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_REWIND or
                PlaybackState.ACTION_FAST_FORWARD or
                (if (state.durationMs > 0L) PlaybackState.ACTION_SEEK_TO else 0L)

        val pbState = PlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (state.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                state.positionMs,
                if (state.isPlaying) 1.0f else 0.0f
            )
            .build()
        session.setPlaybackState(pbState)

        val metaBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, state.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, state.artist)
        if (state.durationMs > 0L) {
            metaBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs)
        }
        state.artworkBitmap?.let { bmp ->
            metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
        }
        session.setMetadata(metaBuilder.build())

        val bmpIdentity = System.identityHashCode(state.artworkBitmap)
        val key = "${state.tabKey}|${state.isPlaying}|${state.title}|${state.artist}|${state.artworkUrl}|$bmpIdentity"
        val seekJumped = abs(state.positionMs - lastNotifPosMs) > 2500L
        val shouldNotify = forceNotify || key != lastNotifKey || seekJumped

        if (state.isPlaying) {
            pendingDetachJob?.cancel()
            pendingDetachJob = null
        }

        if (shouldNotify) {
            lastNotifKey = key
            lastNotifPosMs = state.positionMs
            val notif = buildNotification(state)
            if (state.isPlaying) {
                if (!isForegroundNow) {
                    promoteToForeground(notif)
                } else {
                    notifyManager(notif)
                }
            } else {
                notifyManager(notif)
                if (isForegroundNow && pendingDetachJob?.isActive != true) {
                    pendingDetachJob = serviceScope?.launch {
                        delay(PAUSE_DETACH_GRACE_MS)
                        val latest = controller.mediaState.value
                        if (latest != null && !latest.isPlaying && isForegroundNow) {
                            ServiceCompat.stopForeground(
                                this@BrowserMediaService,
                                ServiceCompat.STOP_FOREGROUND_DETACH
                            )
                            isForegroundNow = false
                            notifyManager(buildNotification(latest))
                        }
                    }
                }
            }
        }
    }

    private fun promoteToForeground(notification: Notification) {
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
        isForegroundNow = ok
    }

    private fun buildEmptyNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.browser_media_notif_fallback_title))
            .build()
    }

    private fun buildNotification(state: BrowserMediaState): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val rewAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_rew),
            getString(R.string.browser_media_action_rew),
            actionPendingIntent(ACTION_REW, 9901)
        ).build()

        val toggleAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                if (state.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            ),
            getString(
                if (state.isPlaying) R.string.browser_media_action_pause else R.string.browser_media_action_play
            ),
            actionPendingIntent(ACTION_TOGGLE, 9902)
        ).build()

        val ffAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_ff),
            getString(R.string.browser_media_action_ff),
            actionPendingIntent(ACTION_FF, 9903)
        ).build()

        val closeAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(R.string.browser_media_action_close),
            actionPendingIntent(ACTION_CLOSE, 9904)
        ).build()

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { token ->
            style.setMediaSession(token)
        }

        builder
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle(state.title)
            .setContentText(state.artist)
            .setOngoing(state.isPlaying)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(launchAppIntent())
            .setDeleteIntent(actionPendingIntent(ACTION_CLOSE, 9905))
            .addAction(rewAction)
            .addAction(toggleAction)
            .addAction(ffAction)
            .addAction(closeAction)
            .setStyle(style)

        state.artworkBitmap?.let { bmp ->
            builder.setLargeIcon(bmp)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun actionPendingIntent(cmd: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, BrowserMediaActionReceiver::class.java).apply {
            action = ACTION_COMMAND
            putExtra(EXTRA_MEDIA_CMD, cmd)
        }
        return PendingIntent.getBroadcast(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun launchAppIntent(): PendingIntent {
        val launch = (packageManager.getLaunchIntentForPackage(packageName) ?: Intent()).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            9900,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.browser_media_notif_channel),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun notifyManager(notification: Notification) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun cancelNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID)
        }
    }
}
