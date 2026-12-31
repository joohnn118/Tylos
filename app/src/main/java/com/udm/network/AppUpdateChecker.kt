package com.udm.network

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

sealed interface AppUpdateCheckResult {
    data class UpToDate(val currentVersion: String) : AppUpdateCheckResult
    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val releaseNotes: String,
        val apkUrl: String?,
        val apkFileName: String,
        val apkSizeBytes: Long,
        val releasePageUrl: String
    ) : AppUpdateCheckResult
    data object NotConfigured : AppUpdateCheckResult
    data class Failed(val message: String) : AppUpdateCheckResult
}

@Singleton
class AppUpdateChecker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient
) {
    private data class ParsedVersion(
        val parts: List<Int>,
        val isPreRelease: Boolean
    )

    companion object {
        const val GITHUB_REPO = "joohnn118/Tylos"
        private const val REQUEST_TIMEOUT_SEC = 10L

        internal fun isNewerVersion(latestRaw: String, currentRaw: String): Boolean {
            val latest = parseVersion(latestRaw) ?: return false
            val current = parseVersion(currentRaw) ?: return false
            val count = maxOf(latest.parts.size, current.parts.size)
            for (i in 0 until count) {
                val l = latest.parts.getOrElse(i) { 0 }
                val c = current.parts.getOrElse(i) { 0 }
                if (l != c) return l > c
            }
            return current.isPreRelease && !latest.isPreRelease
        }

        private fun parseVersion(raw: String): ParsedVersion? {
            val trimmed = raw.trim().removePrefix("v").removePrefix("V")
            if (trimmed.isEmpty()) return null
            val withoutBuild = trimmed.substringBefore('+')
            val dashIdx = withoutBuild.indexOf('-')
            val core = if (dashIdx >= 0) withoutBuild.substring(0, dashIdx) else withoutBuild
            val isPreRelease = dashIdx >= 0 && dashIdx < withoutBuild.lastIndex
            if (core.isEmpty()) return null
            val segments = core.split('.')
            val parts = ArrayList<Int>(segments.size)
            for (seg in segments) {
                if (seg.isEmpty() || !seg.all(Char::isDigit)) return null
                val value = seg.toIntOrNull() ?: return null
                parts += value
            }
            return if (parts.isEmpty()) null else ParsedVersion(parts, isPreRelease)
        }
    }

    fun currentVersionName(): String = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            ).versionName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }
    }.getOrNull().orEmpty().ifBlank { "1.0.0" }

    suspend fun checkLatestRelease(timeoutSeconds: Long = REQUEST_TIMEOUT_SEC): AppUpdateCheckResult =
        withContext(Dispatchers.IO) {
            val repo = GITHUB_REPO.trim().trim('/')
            if (repo.isBlank() || !repo.contains('/') || repo.contains("YOUR_GITHUB", ignoreCase = true)) {
                return@withContext AppUpdateCheckResult.NotConfigured
            }

            val currentVersion = currentVersionName()
            val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
            val effectiveTimeout = timeoutSeconds.coerceIn(3L, 30L)
            val checkClient = client.newBuilder()
                .connectTimeout(effectiveTimeout, TimeUnit.SECONDS)
                .readTimeout(effectiveTimeout, TimeUnit.SECONDS)
                .callTimeout(effectiveTimeout + 4L, TimeUnit.SECONDS)
                .build()

            val request = Request.Builder()
                .url(apiUrl)
                .get()
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Tylos-Android/$currentVersion")
                .build()

            runCatching {
                checkClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@use AppUpdateCheckResult.Failed("HTTP ${resp.code}")
                    }
                    val rawBody = resp.body?.string().orEmpty()
                    if (rawBody.isBlank()) {
                        return@use AppUpdateCheckResult.Failed("Empty response")
                    }
                    val json = JSONObject(rawBody)
                    if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                        return@use AppUpdateCheckResult.UpToDate(currentVersion)
                    }
                    val tagName = json.optString("tag_name").trim()
                        .ifBlank { json.optString("name").trim() }
                    if (tagName.isBlank()) {
                        return@use AppUpdateCheckResult.Failed("Missing release tag")
                    }

                    if (!isNewerVersion(tagName, currentVersion)) {
                        return@use AppUpdateCheckResult.UpToDate(currentVersion)
                    }

                    val releasePageUrl = json.optString("html_url").trim()
                        .ifBlank { "https://github.com/$repo/releases/latest" }
                    val notes = json.optString("body").trim().take(1200)
                    val asset = pickBestApkAsset(json.optJSONArray("assets"))

                    AppUpdateCheckResult.UpdateAvailable(
                        currentVersion = currentVersion,
                        latestVersion = tagName.removePrefix("v").removePrefix("V"),
                        releaseNotes = notes,
                        apkUrl = asset?.first,
                        apkFileName = asset?.second ?: "Tylos-$tagName.apk",
                        apkSizeBytes = asset?.third ?: 0L,
                        releasePageUrl = releasePageUrl
                    )
                }
            }.getOrElse { err ->
                AppUpdateCheckResult.Failed(err.javaClass.simpleName)
            }
        }

    private fun pickBestApkAsset(assets: JSONArray?): Triple<String, String, Long>? {
        if (assets == null || assets.length() == 0) return null
        val apks = ArrayList<Triple<String, String, Long>>()
        for (i in 0 until assets.length()) {
            val item = assets.optJSONObject(i) ?: continue
            val name = item.optString("name").trim()
            val url = item.optString("browser_download_url").trim()
            val size = item.optLong("size", 0L).coerceAtLeast(0L)
            if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://", ignoreCase = true)) {
                apks += Triple(url, name, size)
            }
        }
        if (apks.isEmpty()) return null
        if (apks.size == 1) return apks.first()

        val abis = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.US) }
        for (abi in abis) {
            apks.firstOrNull { it.second.lowercase(Locale.US).contains(abi) }?.let { return it }
        }
        apks.firstOrNull {
            val lower = it.second.lowercase(Locale.US)
            "universal" in lower || ("arm64" !in lower && "armeabi" !in lower && "x86" !in lower)
        }?.let { return it }

        return apks.first()
    }
}