package com.udm.network

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.HttpAuthHandler
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.udm.common.RedactingLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

enum class WebViewProxyStatus {
    DIRECT_OR_SYSTEM,
    APPLIED_HTTP,
    APPLIED_SOCKS5,
    SOCKS5_AUTH_UNSUPPORTED,
    FEATURE_UNSUPPORTED,
    FAILED
}

/**
 * Synchronizes process-wide Chromium WebView proxy & site-profile bypass rules via AndroidX WebKit,
 * and handles HTTP proxy 407 auth challenges with an anti-loop guard.
 * Used independently inside both the main process and :private_browser.
 */
@Singleton
class WebViewProxyBridge @Inject constructor() {

    private data class AuthAttempt(val count: Int, val lastElapsedMs: Long)

    private data class AppliedKey(
        val applyToBrowser: Boolean,
        val mode: NativeProxyController.Mode,
        val host: String,
        val port: Int,
        val hasUsername: Boolean,
        val bypassHosts: List<String>
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val inlineExecutor = Executor { runnable -> runnable.run() }

    private val latestSnapshot = AtomicReference(ProxySnapshot())
    private val lastAppliedKey = AtomicReference<AppliedKey?>(null)
    private val hasAppliedOverride = AtomicBoolean(false)
    private val authAttempts = ConcurrentHashMap<String, AuthAttempt>()
    @Volatile private var lastAuthGeneration: Long = -1L

    private val _status = MutableStateFlow(WebViewProxyStatus.DIRECT_OR_SYSTEM)
    val status: StateFlow<WebViewProxyStatus> = _status.asStateFlow()

    fun apply(
        snapshot: ProxySnapshot,
        onComplete: ((WebViewProxyStatus) -> Unit)? = null
    ) {
        latestSnapshot.set(snapshot)
        if (lastAuthGeneration != snapshot.generation) {
            lastAuthGeneration = snapshot.generation
            authAttempts.clear()
        }

        val config = snapshot.config
        val normalizedHost = NativeProxyController.normalizeProxyHost(config.host)
        val hasUsername = !config.username.isNullOrBlank()
        val normalizedBypass = snapshot.bypassHosts
            .asSequence()
            .map { SiteProfileCodec.normalizeHost(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .toList()

        val desiredKey = AppliedKey(
            applyToBrowser = snapshot.applyToBrowser,
            mode = config.mode,
            host = normalizedHost,
            port = config.port,
            hasUsername = hasUsername,
            bypassHosts = normalizedBypass
        )

        if (lastAppliedKey.get() == desiredKey) {
            onComplete?.invoke(_status.value)
            return
        }

        val isSocksWithAuth = config.mode == NativeProxyController.Mode.SOCKS5 && hasUsername
        val isApplicableProxy = snapshot.applyToBrowser &&
                !isSocksWithAuth &&
                (config.mode == NativeProxyController.Mode.HTTP || config.mode == NativeProxyController.Mode.SOCKS5) &&
                NativeProxyController.isValidHostAndPort(normalizedHost, config.port)

        if (!isApplicableProxy) {
            val targetStatus = if (snapshot.applyToBrowser && isSocksWithAuth) {
                WebViewProxyStatus.SOCKS5_AUTH_UNSUPPORTED
            } else {
                WebViewProxyStatus.DIRECT_OR_SYSTEM
            }

            // Avoid initializing Chromium ProxyController on cold start when no override was ever applied.
            if (!hasAppliedOverride.get()) {
                lastAppliedKey.set(desiredKey)
                _status.value = targetStatus
                onComplete?.invoke(targetStatus)
                return
            }

            runOnMain {
                runCatching {
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                        hasAppliedOverride.set(false)
                        lastAppliedKey.set(desiredKey)
                        _status.value = targetStatus
                        onComplete?.invoke(targetStatus)
                        return@runOnMain
                    }
                    ProxyController.getInstance().clearProxyOverride(inlineExecutor) {
                        hasAppliedOverride.set(false)
                        lastAppliedKey.set(desiredKey)
                        _status.value = targetStatus
                        onComplete?.invoke(targetStatus)
                    }
                }.onFailure { err ->
                    RedactingLogger.w(TAG, "Failed to clear WebView proxy override: ${err.javaClass.simpleName}")
                    _status.value = WebViewProxyStatus.FAILED
                    onComplete?.invoke(WebViewProxyStatus.FAILED)
                }
            }
            return
        }

        val scheme = if (config.mode == NativeProxyController.Mode.SOCKS5) "socks5" else "http"
        val hostLiteral = if (normalizedHost.contains(':')) "[$normalizedHost]" else normalizedHost
        val proxyRule = "$scheme://$hostLiteral:${config.port}"
        val appliedStatus = if (config.mode == NativeProxyController.Mode.SOCKS5) {
            WebViewProxyStatus.APPLIED_SOCKS5
        } else {
            WebViewProxyStatus.APPLIED_HTTP
        }

        runOnMain {
            runCatching {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    lastAppliedKey.set(desiredKey)
                    _status.value = WebViewProxyStatus.FEATURE_UNSUPPORTED
                    onComplete?.invoke(WebViewProxyStatus.FEATURE_UNSUPPORTED)
                    return@runOnMain
                }

                val builder = ProxyConfig.Builder().addProxyRule(proxyRule)
                normalizedBypass.forEach { bypassHost ->
                    builder.addBypassRule(bypassHost)
                    if (bypassHost != "localhost" && !isIpLiteral(bypassHost)) {
                        builder.addBypassRule("*.$bypassHost")
                    }
                }

                ProxyController.getInstance().setProxyOverride(builder.build(), inlineExecutor) {
                    hasAppliedOverride.set(true)
                    lastAppliedKey.set(desiredKey)
                    _status.value = appliedStatus
                    onComplete?.invoke(appliedStatus)
                }
            }.onFailure { err ->
                RedactingLogger.w(TAG, "Failed to apply WebView proxy override: ${err.javaClass.simpleName}")
                _status.value = WebViewProxyStatus.FAILED
                onComplete?.invoke(WebViewProxyStatus.FAILED)
            }
        }
    }

    suspend fun applySuspend(
        snapshot: ProxySnapshot,
        timeoutMs: Long = 2_000L
    ): WebViewProxyStatus = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            apply(snapshot) { resultStatus ->
                if (cont.isActive) {
                    cont.resume(resultStatus)
                }
            }
        }
    } ?: _status.value

    /**
     * Responds to HTTP 407 proxy auth challenges matching the active HTTP proxy host.
     * Returns true if the challenge was handled (proceeded or cancelled due to retry limit),
     * or false if the challenge does not belong to the configured HTTP proxy.
     */
    fun handleHttpAuthRequest(
        host: String?,
        realm: String?,
        handler: HttpAuthHandler?
    ): Boolean {
        if (handler == null) return false
        val snapshot = latestSnapshot.get()
        if (!snapshot.applyToBrowser) return false
        val config = snapshot.config
        if (config.mode != NativeProxyController.Mode.HTTP ||
            config.username.isNullOrBlank() ||
            config.password.isNullOrEmpty()
        ) {
            return false
        }

        val challengeHost = normalizeAuthHost(host)
        val proxyHost = normalizeAuthHost(config.host)
        if (challengeHost.isBlank() || challengeHost != proxyHost) {
            return false
        }

        val now = SystemClock.elapsedRealtime()
        if (authAttempts.size > MAX_TRACKED_CHALLENGES) {
            authAttempts.entries.removeIf { (now - it.value.lastElapsedMs) >= AUTH_WINDOW_MS }
        }

        val attemptKey = "${snapshot.generation}|$challengeHost|${realm.orEmpty()}"
        var exceeded = false
        authAttempts.compute(attemptKey) { _, prev ->
            val nextCount = if (prev != null && (now - prev.lastElapsedMs) < AUTH_WINDOW_MS) {
                prev.count + 1
            } else {
                1
            }
            if (nextCount > MAX_AUTH_ATTEMPTS) {
                exceeded = true
            }
            AuthAttempt(nextCount, now)
        }

        if (exceeded) {
            handler.cancel()
            RedactingLogger.w(TAG, "Cancelled repeated WebView HTTP proxy auth challenge to prevent loop")
            return true
        }

        handler.proceed(config.username, config.password)
        return true
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun normalizeAuthHost(raw: String?): String {
        val trimmed = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("[")) {
            val endBracket = trimmed.indexOf(']')
            if (endBracket > 1) return trimmed.substring(1, endBracket)
        }
        val colonCount = trimmed.count { it == ':' }
        return if (colonCount == 1) trimmed.substringBefore(':') else trimmed
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part -> part.toIntOrNull() in 0..255 }
    }

    private companion object {
        const val TAG = "WebViewProxyBridge"
        const val MAX_AUTH_ATTEMPTS = 3
        const val AUTH_WINDOW_MS = 15_000L
        const val MAX_TRACKED_CHALLENGES = 32
    }
}
