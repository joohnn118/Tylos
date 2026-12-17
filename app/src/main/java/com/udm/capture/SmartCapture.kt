package com.udm.capture

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.textclassifier.TextClassifier
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.udm.common.*
import com.udm.data.*
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import javax.inject.Inject
import javax.inject.Singleton

object UrlValidator {

    sealed interface Verdict {
        data class Valid(val normalised: String, val isHttp: Boolean) : Verdict
        data object Empty : Verdict
        data object Malformed : Verdict
        data object UnsupportedScheme : Verdict
        data object MissingHost : Verdict
    }

    fun validate(raw: String?): Verdict {
        val trimmed = BidiText.strip(raw.orEmpty()).removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) return Verdict.Empty
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) return Verdict.Malformed

        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return Verdict.Malformed
        val scheme = uri.scheme?.lowercase() ?: return Verdict.Malformed
        if (scheme != "http" && scheme != "https") return Verdict.UnsupportedScheme

        val host = uri.host
        if (host.isNullOrBlank()) return Verdict.MissingHost
        val isIpv6Literal = host.startsWith("[") && host.endsWith("]") && host.contains(':')
        val isDomainOrIpv4 = host.contains('.') && !host.startsWith('.') && !host.endsWith('.')
        if (!isIpv6Literal && !isDomainOrIpv4) return Verdict.MissingHost

        return Verdict.Valid(trimmed, isHttp = scheme == "http")
    }

    fun isAccepted(verdict: Verdict): Boolean = verdict is Verdict.Valid
}

object UrlExtractor {

    private val URL_REGEX = Regex("""(?:https?://|magnet:\?)[^\s<>"'\\^`{|}]+""", RegexOption.IGNORE_CASE)
    private val TRAILING_PUNCT = setOf('.', ',', ';', ':', '!', '?', '}', '>', '"', '\'')

    fun firstOrNull(text: String?): String? = all(text).firstOrNull()

    fun all(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        URL_REGEX.findAll(text).forEach {
            val cleaned = strip(it.value)
            if (cleaned.isNotEmpty()) seen.add(cleaned)
        }
        return seen.toList()
    }

    private fun strip(raw: String): String {
        var end = raw.length
        while (end > 0) {
            val ch = raw[end - 1]
            when {
                ch in TRAILING_PUNCT -> end--
                ch == ')' -> {
                    val sub = raw.substring(0, end)
                    if (sub.count { it == ')' } > sub.count { it == '(' }) end-- else break
                }
                ch == ']' -> {
                    val sub = raw.substring(0, end)
                    if (sub.count { it == ']' } > sub.count { it == '[' }) end-- else break
                }
                else -> break
            }
        }
        return raw.substring(0, end)
    }
}

object BatchParser {

    const val MAX_LINES_ACCEPTED = 1000
    const val MAX_INPUT_BYTES = 5 * 1024 * 1024

    data class Result(
        val accepted: List<String>,
        val rejected: List<Rejection>,
        val truncated: Boolean,
        val oversized: Boolean
    ) {
        val isEmpty: Boolean get() = accepted.isEmpty() && rejected.isEmpty()
        val hasInsecure: Boolean get() = accepted.any { it.startsWith("http://", ignoreCase = true) }
    }

    data class Rejection(val raw: String, val reason: UrlValidator.Verdict)

    fun parse(input: String): Result {
        val strippedBom = input.removePrefix("\uFEFF")
        val oversized = strippedBom.length > MAX_INPUT_BYTES
        val source = if (oversized) strippedBom.substring(0, MAX_INPUT_BYTES) else strippedBom

        val raw = source.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .flatMap { line -> line.split(Regex("""\s+""")).asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        val truncated = raw.size > MAX_LINES_ACCEPTED
        val limited = if (truncated) raw.take(MAX_LINES_ACCEPTED) else raw

        val accepted = LinkedHashSet<String>()
        val rejected = mutableListOf<Rejection>()
        for (candidate in limited) {
            when (val verdict = UrlValidator.validate(candidate)) {
                is UrlValidator.Verdict.Valid -> accepted.add(verdict.normalised)
                else -> rejected.add(Rejection(candidate, verdict))
            }
        }
        return Result(accepted.toList(), rejected, truncated, oversized)
    }
}

@Singleton
class TxtFileImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: AppDispatchers
) {
    companion object {
        private const val TAG = "TxtImport"
        private const val READ_CAP_BYTES = BatchParser.MAX_INPUT_BYTES.toLong() + 1L
    }

    suspend fun load(uri: Uri): BatchParser.Result = withContext(dispatchers.io) {
        val text = runCatching { readCapped(uri) }
            .onFailure { RedactingLogger.w(TAG, "Read failed: ${it.javaClass.simpleName}") }
            .getOrNull() ?: ""
        BatchParser.parse(text)
    }

    private fun readCapped(uri: Uri): String {
        val builder = StringBuilder()
        context.contentResolver.openInputStream(uri)?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                val buffer = CharArray(16 * 1024)
                while (true) {
                    val read = reader.read(buffer)
                    if (read == -1) break
                    val room = (READ_CAP_BYTES - builder.length).toInt().coerceAtLeast(0)
                    if (room == 0) break
                    builder.append(buffer, 0, minOf(read, room))
                }
            }
        }
        return builder.toString()
    }
}

@Singleton
class ClipboardObserver @Inject constructor(
    @ApplicationContext private val context: Context
) : DefaultLifecycleObserver {

    data class Suggestion(val sourceDescriptionLabel: String?)
    private val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val _suggestion = MutableStateFlow<Suggestion?>(null)
    val suggestion: StateFlow<Suggestion?> = _suggestion.asStateFlow()
    @Volatile private var enabled: Boolean = false
    @Volatile private var attached: Boolean = false
    @Volatile private var lastOverlayTimestamp: Long = -1L
    @Volatile private var lastOverlayUrl: String? = null
    @Volatile private var lastCheckedTimestamp: Long = -1L
    @Volatile private var lastCheckedUrl: String? = null
    @Volatile private var dismissedTimestamp: Long =
        runCatching { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getLong(KEY_DISMISSED_TS, -1L) }
            .getOrDefault(-1L)
    @Volatile private var dismissedUrl: String? = null
    private val listener = ClipboardManager.OnPrimaryClipChangedListener { onClipChanged() }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            _suggestion.value = null
        } else if (attached) {
            onClipChanged()
        }
    }

    fun dismissCurrent(consumedUrl: String? = null) {
        val desc = runCatching { manager?.primaryClipDescription }.getOrNull()
        if (desc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && desc.timestamp > 0L) {
            dismissedTimestamp = desc.timestamp
            runCatching { prefs.edit().putLong(KEY_DISMISSED_TS, desc.timestamp).apply() }
        }
        val urlToDismiss = consumedUrl ?: lastCheckedUrl
        if (!urlToDismiss.isNullOrBlank()) {
            dismissedUrl = urlToDismiss
        }
        _suggestion.value = null
    }
    override fun onResume(owner: LifecycleOwner) {
        val cm = manager ?: return
        if (!attached) {
            runCatching { cm.addPrimaryClipChangedListener(listener) }
                .onSuccess { attached = true }
                .onFailure { RedactingLogger.w(TAG, "Clipboard listener attach failed") }
        }
        onClipChanged()
    }

    override fun onPause(owner: LifecycleOwner) {
        if (attached) {
            runCatching { manager?.removePrimaryClipChangedListener(listener) }
            attached = false
        }
        _suggestion.value = null
    }

    private fun onClipChanged() {
        if (!enabled) {
            _suggestion.value = null
            return
        }
        val cm = manager ?: return
        val description = runCatching { cm.primaryClipDescription }.getOrNull()
        if (description == null || isSensitiveClip(description)) {
            _suggestion.value = null
            return
        }
        val mentionsText = (0 until description.mimeTypeCount).any {
            val mime = description.getMimeType(it)
            mime == "text/plain" || mime.startsWith("text/")
        }
        if (!mentionsText) {
            _suggestion.value = null
            return
        }
        val ts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) description.timestamp else 0L
        if (ts > 0L) {
            if (ts <= dismissedTimestamp) {
                _suggestion.value = null
                return
            }
            val now = System.currentTimeMillis()
            if (now >= ts && (now - ts) > MAX_CLIP_AGE_MS) {
                _suggestion.value = null
                return
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            description.classificationStatus == ClipDescription.CLASSIFICATION_COMPLETE
        ) {
            val urlScore = runCatching {
                description.getConfidenceScore(TextClassifier.TYPE_URL)
            }.getOrDefault(0f)
            _suggestion.value = if (urlScore >= MIN_URL_CONFIDENCE) {
                Suggestion(description.label?.toString())
            } else {
                null
            }
            return
        }

        val detectedUrl = if (ts > 0L && ts == lastCheckedTimestamp) {
            lastCheckedUrl
        } else {
            val extracted = readUrlSilently()
            if (ts > 0L) {
                lastCheckedTimestamp = ts
                lastCheckedUrl = extracted
            }
            extracted
        }

        if (detectedUrl == null || detectedUrl == dismissedUrl) {
            _suggestion.value = null
        } else {
            _suggestion.value = Suggestion(description.label?.toString())
        }
    }

    private fun isSensitiveClip(description: ClipDescription): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val extras = description.extras ?: return false
        val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            "android.content.extra.IS_SENSITIVE"
        }
        return extras.getBoolean(key, false)
    }

    fun readUrlOnUserTap(): String? {
        val extracted = readUrlSilently()
        dismissCurrent(extracted)
        return extracted
    }

    private fun readUrlSilently(): String? {
        val cm = manager ?: return null
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null
        if (clip.itemCount == 0) return null
        val text = clip.getItemAt(0).coerceToText(context)?.toString() ?: return null
        return UrlExtractor.firstOrNull(text)
    }

    fun readUrlForSearchOverlay(): String? {
        val cm = manager ?: return null
        val desc = runCatching { cm.primaryClipDescription }.getOrNull() ?: return null
        if (isSensitiveClip(desc)) return null
        val hasText = (0 until desc.mimeTypeCount).any { idx ->
            val mime = desc.getMimeType(idx)
            mime == "text/plain" || mime.startsWith("text/")
        }
        if (!hasText) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ts = desc.timestamp
            if (ts > 0L && ts == lastOverlayTimestamp) {
                return lastOverlayUrl
            }
            val extracted = readUrlSilently()
            lastOverlayTimestamp = ts
            lastOverlayUrl = extracted
            return extracted
        }
        return readUrlSilently()
    }
    fun readTextOnUserTap(): String? {
        val cm = manager ?: return null
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0)
            .coerceToText(context)
            ?.toString()
            ?.trim()
            ?.take(2048)
            ?.takeIf { it.isNotEmpty() }
    }
    private companion object {
        const val TAG = "Clipboard"
        const val PREFS_NAME = "tylos_clipboard_prefs"
        const val KEY_DISMISSED_TS = "dismissed_clip_ts"
        const val MAX_CLIP_AGE_MS = 10L * 60L * 1000L
        const val MIN_URL_CONFIDENCE = 0.85f
    }
}

object ShareIntentParser {

    data class Payload(
        val urls: List<String>,
        val suggestedName: String?,
        val torrentFileUris: List<Uri> = emptyList()
    )

    fun parse(intent: Intent?): Payload {
        if (intent == null) return Payload(emptyList(), null)
        return when (intent.action) {
            Intent.ACTION_SEND -> parseSend(intent)
            Intent.ACTION_SEND_MULTIPLE -> parseSendMultiple(intent)
            Intent.ACTION_VIEW -> parseView(intent)
            else -> Payload(emptyList(), null)
        }
    }

    private fun parseSend(intent: Intent): Payload {
        val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)
            ?.toString()
            ?.takeIf { it.isNotBlank() }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: intent.getStringExtra(Intent.EXTRA_HTML_TEXT)
        val fromText = UrlExtractor.all(text)
        if (fromText.isNotEmpty()) return Payload(fromText, subject)

        val stream = intent.streamUri()
        val scheme = stream?.scheme?.lowercase()
        if (stream != null && (scheme == "http" || scheme == "https" || scheme == "magnet")) {
            return Payload(listOf(stream.toString()), subject)
        }
        if (stream != null && (scheme == "content" || scheme == "file") && isTorrentUri(stream, intent.type)) {
            return Payload(emptyList(), subject, listOf(stream))
        }
        return Payload(emptyList(), subject)
    }

    private fun parseSendMultiple(intent: Intent): Payload {
        val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)
            ?.toString()
            ?.takeIf { it.isNotBlank() }
        val collected = LinkedHashSet<String>()
        val torrentUris = mutableListOf<Uri>()
        intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.forEach { item ->
            collected.addAll(UrlExtractor.all(item?.toString()))
        }
        intent.streamUriList().forEach { uri ->
            val scheme = uri.scheme?.lowercase()
            when {
                scheme == "http" || scheme == "https" || scheme == "magnet" -> collected.add(uri.toString())
                (scheme == "content" || scheme == "file") && isTorrentUri(uri, intent.type) -> torrentUris.add(uri)
            }
        }
        return Payload(collected.toList(), subject, torrentUris)
    }

    private fun parseView(intent: Intent): Payload {
        val data = intent.data ?: return Payload(emptyList(), null)
        val scheme = data.scheme?.lowercase()
        if (scheme == "http" || scheme == "https" || scheme == "magnet") {
            return Payload(listOf(data.toString()), null)
        }
        if ((scheme == "content" || scheme == "file") && isTorrentUri(data, intent.type)) {
            return Payload(emptyList(), null, listOf(data))
        }
        return Payload(emptyList(), null)
    }

    private fun isTorrentUri(uri: Uri, mimeType: String?): Boolean {
        if (mimeType.equals("application/x-bittorrent", ignoreCase = true)) return true
        val path = uri.lastPathSegment ?: uri.path ?: return false
        return path.endsWith(".torrent", ignoreCase = true)
    }
    @Suppress("DEPRECATION")
    private fun Intent.streamUri(): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            getParcelableExtra(Intent.EXTRA_STREAM)
        }

    @Suppress("DEPRECATION")
    private fun Intent.streamUriList(): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        }
}

@Singleton
class DuplicateResolver @Inject constructor(
    private val downloadDao: DownloadDao
) {
    sealed interface Verdict {
        data object Unique : Verdict
        data class DuplicateOf(val existingId: Long, val status: DownloadStatus) : Verdict
    }

    suspend fun check(candidate: DownloadEntity): Verdict {
        val key = candidate.normalizedKey ?: return Verdict.Unique
        val existing = downloadDao.findByNormalizedKeyExcluding(key, candidate.id) ?: return Verdict.Unique
        if (existing.status == DownloadStatus.CANCELLED) return Verdict.Unique
        return Verdict.DuplicateOf(existing.id, existing.status)
    }
}

object CategoryIndex {
    enum class Group(val key: String) {
        ALL("all"),
        VIDEOS("videos"),
        AUDIO("audio"),
        DOCUMENTS("documents"),
        ARCHIVES("archives"),
        APKS("apks"),
        IMAGES("images"),
        OTHER("other")
    }

    fun groupOf(category: FileCategory): Group = when (category) {
        FileCategory.VIDEO -> Group.VIDEOS
        FileCategory.AUDIO -> Group.AUDIO
        FileCategory.DOCUMENT -> Group.DOCUMENTS
        FileCategory.ARCHIVE -> Group.ARCHIVES
        FileCategory.APK -> Group.APKS
        FileCategory.IMAGE -> Group.IMAGES
        FileCategory.OTHER -> Group.OTHER
    }

    fun activeGroups(categories: List<FileCategory>): List<Group> {
        val present = categories.map { groupOf(it) }.toSet()
        return Group.entries.filter { it == Group.ALL || it in present }
    }
}
