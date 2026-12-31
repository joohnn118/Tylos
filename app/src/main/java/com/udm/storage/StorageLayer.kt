package com.udm.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.udm.common.*
import com.udm.data.SettingsDataStore
import com.udm.download.WorkerEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Calendar
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

object FileNameSanitizer {
    private val illegal = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|', '\u0000')
    private val extraBidiControls = charArrayOf('\u061C')
    private val reserved = setOf(
        "con", "prn", "aux", "nul",
        "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    )
    private val harmlessExtensions = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt",
        "jpg", "jpeg", "png", "gif", "webp", "mp3", "mp4", "mkv"
    )
    private const val MAX_UTF8_BYTES = 200

    fun sanitize(raw: String): String {
        var name = BidiText.strip(raw)
            .filterNot { it in extraBidiControls }
            .trim()
            .replace("\n", "")
            .replace("\r", "")
            .filter { it.code >= 0x20 }

        name = name.substringAfterLast('/').substringAfterLast('\\')
        name = name.replace("..", "_")
        illegal.forEach { name = name.replace(it, '_') }
        name = name.trim('.', ' ')

        if (name.isBlank()) name = "download"
        if (name.substringBeforeLast('.').lowercase(Locale.US) in reserved) {
            name = "_$name"
        }

        if (name.toByteArray(Charsets.UTF_8).size > MAX_UTF8_BYTES) {
            val dotIdx = name.lastIndexOf('.')
            if (dotIdx > 0) {
                val extension = name.substring(dotIdx + 1)
                val stem = name.substring(0, dotIdx)
                val extBytes = extension.toByteArray(Charsets.UTF_8).size
                if (extension.isNotEmpty() && extBytes <= 32 && extBytes + 1 < MAX_UTF8_BYTES) {
                    val maxStemBytes = MAX_UTF8_BYTES - extBytes - 1
                    val truncatedStem = truncateUtf8(stem, maxStemBytes).trimEnd('.', ' ')
                    name = if (truncatedStem.isNotEmpty()) {
                        "$truncatedStem.$extension"
                    } else {
                        truncateUtf8(name, MAX_UTF8_BYTES)
                    }
                } else {
                    name = truncateUtf8(name, MAX_UTF8_BYTES)
                }
            } else {
                name = truncateUtf8(name, MAX_UTF8_BYTES)
            }
            name = name.trim('.', ' ')
            if (name.isBlank()) name = "download"
        }
        return name
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0 || value.isEmpty()) return ""
        val sb = StringBuilder(value.length)
        var usedBytes = 0
        var i = 0
        while (i < value.length) {
            val codePoint = value.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            val chunk = value.substring(i, i + charCount)
            val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
            if (usedBytes + chunkBytes > maxBytes) break
            sb.append(chunk)
            usedBytes += chunkBytes
            i += charCount
        }
        return sb.toString()
    }

    fun withSuffix(fileName: String, index: Int): String {
        if (index <= 0) return fileName
        val dotIdx = fileName.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx == fileName.length - 1) {
            return "$fileName ($index)"
        }
        val stem = fileName.substring(0, dotIdx)
        val extension = fileName.substring(dotIdx + 1)
        return "$stem ($index).$extension"
    }

    fun isMisleading(fileName: String, mimeType: String?): Boolean {
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        val stem = fileName.substringBeforeLast('.', "")
        val decoyExtension = stem.substringAfterLast('.', "").lowercase(Locale.US)

        val isApkMime = cleanMime == "application/vnd.android.package-archive"
        if (isApkMime && extension in harmlessExtensions) return true
        if (extension == "apk" && decoyExtension in harmlessExtensions) return true
        return false
    }
}

object CategoryFolderRouter {
    fun folderNameFor(category: FileCategory): String = when (category) {
        FileCategory.VIDEO -> "Videos"
        FileCategory.AUDIO -> "Audio"
        FileCategory.DOCUMENT -> "Documents"
        FileCategory.ARCHIVE -> "Archives"
        FileCategory.APK -> "APKs"
        FileCategory.IMAGE -> "Images"
        FileCategory.OTHER -> "Other"
    }

    fun allFolderNames(): List<String> = FileCategory.entries.map { folderNameFor(it) }
}

object SmartAutoRenamer {
    const val DEFAULT_PATTERN = "{name}"

    private val FILENAME_QUERY_KEYS = listOf(
        "response-content-disposition",
        "rscd",
        "filename",
        "file",
        "file_name",
        "fname",
        "attname",
        "name",
        "title",
        "download"
    )

    private val GENERIC_STEMS = setOf(
        "download", "downloadfile", "file", "index", "get", "dl",
        "attachment", "media", "stream", "video", "audio", "document"
    )

    private val SCRIPT_EXTENSIONS = setOf(
        "php", "asp", "aspx", "jsp", "cgi", "do", "action", "ashx", "cfm", "pl", "py"
    )

    private val FALLBACK_MIME_EXT = mapOf(
        "application/vnd.android.package-archive" to "apk",
        "video/x-matroska" to "mkv",
        "video/mp4" to "mp4",
        "video/webm" to "webm",
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/flac" to "flac",
        "audio/opus" to "opus",
        "application/pdf" to "pdf",
        "application/zip" to "zip",
        "application/x-rar-compressed" to "rar",
        "application/vnd.rar" to "rar",
        "application/x-7z-compressed" to "7z",
        "application/gzip" to "gz",
        "application/x-tar" to "tar",
        "application/epub+zip" to "epub",
        "image/webp" to "webp",
        "image/avif" to "avif",
        "image/heic" to "heic"
    )

    fun extractFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        Regex("""filename\*\s*=\s*[^']*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
            .find(disposition)?.groupValues?.get(1)?.let { raw ->
                val decoded = safePercentDecode(raw.trim().trim('"'))
                if (decoded.isNotBlank()) return decoded
            }
        Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
            .find(disposition)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
            ?.let { return safePercentDecode(it) }
        Regex("""filename\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE)
            .find(disposition)?.groupValues?.get(1)?.trim()?.trim('"')?.takeIf { it.isNotBlank() }
            ?.let { return safePercentDecode(it) }
        return null
    }

    fun extractFromUrlParams(rawUrl: String): String? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        if (!uri.isHierarchical) return null
        val paramNames = runCatching { uri.queryParameterNames }.getOrNull() ?: return null
        if (paramNames.isEmpty()) return null

        val lowerMap = paramNames.associateBy { it.lowercase(Locale.US) }
        for (key in FILENAME_QUERY_KEYS) {
            val actualKey = lowerMap[key] ?: continue
            val rawVal = runCatching { uri.getQueryParameter(actualKey) }.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: continue

            val extracted = if (key == "response-content-disposition" || key == "rscd") {
                extractFromDisposition(safePercentDecode(rawVal))
            } else {
                safePercentDecode(rawVal.replace('+', ' '))
            }?.trim()?.takeIf { it.isNotBlank() } ?: continue

            val candidate = extracted.substringAfterLast('/').substringAfterLast('\\').trim()
            if (candidate.isNotBlank() && !isGenericName(candidate)) {
                return FileNameSanitizer.sanitize(candidate)
            }
        }
        return null
    }

    fun inferFromUrl(
        rawUrl: String,
        extractUrlParams: Boolean = true,
        mimeType: String? = null
    ): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return null

        if (extractUrlParams) {
            extractFromUrlParams(trimmed)?.let {
                return repairName(it, trimmed, mimeType)
            }
        }

        val fromPath = trimmed.substringBefore('?').substringBefore('#')
            .substringAfterLast('/')
            .takeIf { it.isNotBlank() }
        if (fromPath != null) {
            val repaired = repairName(fromPath, trimmed, mimeType)
            if (!isGenericName(repaired) || mimeType != null) {
                return repaired
            }
        }

        val ext = extensionForMime(mimeType)
        return if (ext != null) FileNameSanitizer.sanitize("download.$ext") else null
    }

    fun repairName(rawName: String, sourceUrl: String = "", mimeType: String? = null): String {
        val decoded = safePercentDecode(rawName)
            .replace(Regex("""\s+"""), " ")
            .trim()
        var clean = FileNameSanitizer.sanitize(decoded)

        val extFromMime = extensionForMime(mimeType)
        if (extFromMime != null) {
            val dotIdx = clean.lastIndexOf('.')
            val currentExt = if (dotIdx > 0 && dotIdx < clean.length - 1) {
                clean.substring(dotIdx + 1).lowercase(Locale.US)
            } else {
                ""
            }
            val currentStem = if (dotIdx > 0) clean.substring(0, dotIdx) else clean

            clean = when {
                currentExt.isEmpty() -> "$clean.$extFromMime"
                currentExt in SCRIPT_EXTENSIONS -> "$currentStem.$extFromMime"
                currentExt == "bin" && extFromMime != "bin" -> "$currentStem.$extFromMime"
                else -> clean
            }
        }

        if (clean == "download" && sourceUrl.isNotBlank()) {
            val hostLabel = runCatching { Uri.parse(sourceUrl).host }
                .getOrNull()
                ?.lowercase(Locale.US)
                ?.removePrefix("www.")
                ?.substringBefore('.')
                ?.takeIf { it.length >= 2 }
            if (hostLabel != null) {
                clean = if (extFromMime != null) "${hostLabel}_download.$extFromMime" else "${hostLabel}_download"
            }
        }
        return FileNameSanitizer.sanitize(clean)
    }

    fun applyPattern(
        originalFileName: String,
        sourceUrl: String,
        pattern: String,
        sequenceNumber: Int,
        calendarSystem: CalendarSystem,
        category: FileCategory? = null,
        locale: Locale = Locale.getDefault(),
        nowEpochMs: Long = System.currentTimeMillis()
    ): String {
        val safeOriginal = FileNameSanitizer.sanitize(originalFileName)
        val trimmedPattern = pattern.trim().ifBlank { DEFAULT_PATTERN }
        if (trimmedPattern == DEFAULT_PATTERN) return safeOriginal

        val dotIdx = safeOriginal.lastIndexOf('.')
        val stem = if (dotIdx > 0) safeOriginal.substring(0, dotIdx) else safeOriginal
        val ext = if (dotIdx > 0 && dotIdx < safeOriginal.length - 1) safeOriginal.substring(dotIdx + 1) else ""

        val dateToken = formatSafeDateToken(nowEpochMs, calendarSystem, locale)
        val hostToken = runCatching { Uri.parse(sourceUrl).host }
            .getOrNull()
            ?.lowercase(Locale.US)
            ?.removePrefix("www.")
            ?.takeIf { it.isNotBlank() }
            ?: "host"
        val seqToken = String.format(Locale.US, "%03d", sequenceNumber.coerceAtLeast(1))
        val categoryToken = CategoryFolderRouter.folderNameFor(category ?: FileCategory.OTHER)

        val usesExplicitExt = trimmedPattern.contains("{ext}", ignoreCase = true)
        var rendered = trimmedPattern
            .replace("{name}", stem, ignoreCase = true)
            .replace("{ext}", ext, ignoreCase = true)
            .replace("{date}", dateToken, ignoreCase = true)
            .replace("{host}", hostToken, ignoreCase = true)
            .replace("{seq}", seqToken, ignoreCase = true)
            .replace("{category}", categoryToken, ignoreCase = true)

        rendered = rendered.trim().trimEnd('.')
        if (rendered.isBlank()) rendered = stem
        if (!usesExplicitExt && ext.isNotEmpty() && !rendered.endsWith(".$ext", ignoreCase = true)) {
            rendered = "$rendered.$ext"
        }
        return FileNameSanitizer.sanitize(rendered)
    }

    fun isGenericName(fileName: String): Boolean {
        val clean = FileNameSanitizer.sanitize(fileName)
        val dotIdx = clean.lastIndexOf('.')
        val stem = (if (dotIdx > 0) clean.substring(0, dotIdx) else clean).lowercase(Locale.US)
        val ext = if (dotIdx > 0 && dotIdx < clean.length - 1) {
            clean.substring(dotIdx + 1).lowercase(Locale.US)
        } else {
            ""
        }
        return stem in GENERIC_STEMS || ext in SCRIPT_EXTENSIONS
    }

    fun extensionForMime(mimeType: String?): String? {
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US)
            ?.takeIf { it.isNotBlank() && it != "application/octet-stream" && it != "binary/octet-stream" }
            ?: return null
        return FALLBACK_MIME_EXT[cleanMime]
            ?: runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(cleanMime) }
                .getOrNull()
                ?.lowercase(Locale.US)
                ?.takeIf { it.isNotBlank() && it != "bin" }
    }

    /**
     * Decodes valid %XX UTF-8 sequences (up to 2 passes for double-encoded links)
     * without throwing on literal '%' characters such as "50%_sale.pdf".
     */
    fun safePercentDecode(input: String): String {
        var current = input
        repeat(2) {
            if (!current.contains('%')) return current
            val next = decodeOnce(current)
            if (next == current) return current
            current = next
        }
        return current
    }

    private fun decodeOnce(input: String): String {
        val out = StringBuilder(input.length)
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < input.length) {
            if (input[i] == '%' && i + 2 < input.length) {
                val hi = hexDigit(input[i + 1])
                val lo = hexDigit(input[i + 2])
                if (hi != -1 && lo != -1) {
                    bytes.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (bytes.size() > 0) {
                out.append(bytes.toByteArray().toString(Charsets.UTF_8))
                bytes.reset()
            }
            out.append(input[i])
            i++
        }
        if (bytes.size() > 0) {
            out.append(bytes.toByteArray().toString(Charsets.UTF_8))
        }
        return out.toString()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun formatSafeDateToken(
        epochMs: Long,
        calendarSystem: CalendarSystem,
        locale: Locale
    ): String {
        val cal = Calendar.getInstance().apply { timeInMillis = epochMs }
        val resolved = when (calendarSystem) {
            CalendarSystem.AUTO -> if (locale.language == "fa") CalendarSystem.JALALI else CalendarSystem.GREGORIAN
            else -> calendarSystem
        }
        return if (resolved == CalendarSystem.JALALI) {
            val j = JalaliDate.fromGregorian(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
            String.format(Locale.US, "%04d-%02d-%02d", j.year, j.month, j.day)
        } else {
            String.format(
                Locale.US,
                "%04d-%02d-%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
        }
    }
}

@Singleton
open class StorageSpaceChecker @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "SpaceCheck"
        const val SAFETY_MARGIN_BYTES = 64L * 1024 * 1024
    }

    sealed interface Verdict {
        data object Ok : Verdict
        data class Insufficient(
            val availableBytes: Long,
            val requiredBytes: Long,
            val onStaging: Boolean = true
        ) : Verdict
    }

    open fun stagingDirectory(): File = File(context.filesDir, "staging").apply { if (!exists()) mkdirs() }
    open fun availableBytes(directory: File): Long = try {
        val stat = StatFs(directory.absolutePath)
        stat.availableBlocksLong * stat.blockSizeLong
    } catch (e: Exception) {
        RedactingLogger.w(TAG, "StatFs failed, assuming space is available")
        Long.MAX_VALUE
    }

    fun availableStagingBytes(): Long = availableBytes(stagingDirectory())

    fun availableStagingBytesOrNull(): Long? = try {
        val stat = StatFs(stagingDirectory().absolutePath)
        stat.availableBlocksLong * stat.blockSizeLong
    } catch (e: Exception) {
        RedactingLogger.w(TAG, "StatFs failed for strict staging check")
        null
    }

    fun destinationFreeBytes(treeUri: String): Long? = runCatching {
        val uri = Uri.parse(treeUri)
        val authority = uri.authority ?: return null
        val rootsUri = DocumentsContract.buildRootsUri(authority)
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        val expectedRootId = treeDocId?.substringBefore(':')

        val fromRoots = context.contentResolver.query(
            rootsUri,
            arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_AVAILABLE_BYTES
            ),
            null,
            null,
            null
        )?.use { cursor ->
            val rootIdIdx = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_ROOT_ID)
            val availIdx = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_AVAILABLE_BYTES)
            if (availIdx == -1) return@use null

            var singleRootFallback: Long? = null
            var validRowCount = 0

            while (cursor.moveToNext()) {
                if (cursor.isNull(availIdx)) continue
                val bytes = cursor.getLong(availIdx)
                if (bytes <= 0L) continue

                validRowCount++
                val rootId = if (rootIdIdx != -1 && !cursor.isNull(rootIdIdx)) {
                    cursor.getString(rootIdIdx)
                } else {
                    null
                }

                if (expectedRootId != null && (rootId == expectedRootId || rootId == treeDocId)) {
                    return@use bytes
                }
                if (singleRootFallback == null) {
                    singleRootFallback = bytes
                }
            }
            if (validRowCount == 1) singleRootFallback else null
        }

        if (fromRoots != null && fromRoots > 0L) return@runCatching fromRoots

        if (treeDocId != null) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(uri, treeDocId)
            val statBytes = context.contentResolver.openFileDescriptor(docUri, "r")?.use { pfd ->
                val stat = Os.fstatvfs(pfd.fileDescriptor)
                stat.f_bavail * stat.f_frsize
            }
            if (statBytes != null && statBytes > 0L) return@runCatching statBytes
        }
        null
    }.onFailure {
        RedactingLogger.w(TAG, "destinationFreeBytes failed: ${it.javaClass.simpleName}")
    }.getOrNull()

    private fun isSameInternalStorageVolume(treeUri: String): Boolean {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return false
        if (uri.authority != "com.android.externalstorage.documents") return false
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?: uri.lastPathSegment
            ?: return false
        return docId.startsWith("primary:", ignoreCase = true)
    }

    fun check(
        totalBytes: Long?,
        destinationTreeUri: String?,
        alreadyStagedBytes: Long = 0L
    ): Verdict {
        if (totalBytes == null || totalBytes <= 0L) return Verdict.Ok
        val remainingStaging = (totalBytes - alreadyStagedBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
        val usesPublicMediaStore = destinationTreeUri == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val sharesInternalVolume = usesPublicMediaStore ||
                (destinationTreeUri != null && isSameInternalStorageVolume(destinationTreeUri))

        // When publishing to shared internal SAF/MediaStore storage, both the staged file and the copy
        // temporarily coexist on the same partition until commit finishes.
        val stagingRequired = if (sharesInternalVolume) {
            remainingStaging + totalBytes + SAFETY_MARGIN_BYTES
        } else {
            remainingStaging + SAFETY_MARGIN_BYTES
        }

        val stagingFree = availableStagingBytes()
        if (stagingFree < stagingRequired) {
            return Verdict.Insufficient(stagingFree, stagingRequired, onStaging = true)
        }

        if (destinationTreeUri != null && !sharesInternalVolume) {
            val destFree = destinationFreeBytes(destinationTreeUri)
            if (destFree != null && destFree < totalBytes) {
                return Verdict.Insufficient(destFree, totalBytes, onStaging = false)
            }
        }
        return Verdict.Ok
    }
}

@Singleton
class StagingManager @Inject constructor(
    private val spaceChecker: StorageSpaceChecker
) {
    companion object {
        private const val TAG = "Staging"
        const val PREALLOCATE_LIMIT_BYTES = 2L * 1024 * 1024 * 1024
    }

    fun stagingFile(downloadId: Long): File =
        File(spaceChecker.stagingDirectory(), "$downloadId.part")

    fun stagingFileFor(downloadId: Long): File = stagingFile(downloadId)

    fun existingBytes(downloadId: Long): Long {
        val file = stagingFile(downloadId)
        return if (file.exists()) file.length() else 0L
    }

    /** Single-connection append mode: file length always equals bytes written. */
    fun openForAppend(downloadId: Long): RandomAccessFile =
        RandomAccessFile(stagingFile(downloadId), "rw")

    /** Positioned mode used by segmented downloads where segment rows track byte offsets. */
    fun open(downloadId: Long, totalBytes: Long?): RandomAccessFile {
        val file = stagingFile(downloadId)
        val isNew = !file.exists() || file.length() == 0L
        val raf = RandomAccessFile(file, "rw")
        if (isNew && totalBytes != null && totalBytes in 1..PREALLOCATE_LIMIT_BYTES) {
            val allocated = runCatching {
                Os.posix_fallocate(raf.fd, 0L, totalBytes)
                true
            }.getOrDefault(false)
            if (!allocated) {
                runCatching { raf.setLength(totalBytes) }
                    .onFailure { RedactingLogger.w(TAG, "Pre-allocation skipped") }
            }
        }
        return raf
    }

    fun torrentStagingRoot(): File =
        File(spaceChecker.stagingDirectory(), "torrents").apply { if (!exists()) mkdirs() }

    fun torrentStagingDir(downloadId: Long): File =
        File(torrentStagingRoot(), downloadId.toString()).apply { if (!exists()) mkdirs() }

    fun torrentFilesDir(downloadId: Long): File =
        File(torrentStagingDir(downloadId), "files").apply { if (!exists()) mkdirs() }

    fun torrentResumeFile(downloadId: Long): File =
        File(torrentStagingDir(downloadId), "fastresume.dat")

    fun torrentMetaRoot(): File =
        File(spaceChecker.stagingDirectory().parentFile, "torrents_meta").apply { if (!exists()) mkdirs() }

    fun torrentMetaFile(downloadId: Long): File =
        File(torrentMetaRoot(), "$downloadId.torrent")

    fun torrentTempDir(): File =
        File(torrentStagingRoot(), "_tmp").apply { if (!exists()) mkdirs() }

    fun deleteTorrentStaging(downloadId: Long) {
        val dir = File(torrentStagingRoot(), downloadId.toString())
        if (dir.exists()) {
            runCatching { dir.deleteRecursively() }
                .onFailure { RedactingLogger.w(TAG, "Could not delete torrent staging dir for $downloadId") }
        }
    }

    fun deleteTorrentMeta(downloadId: Long) {
        val meta = File(torrentMetaRoot(), "$downloadId.torrent")
        if (meta.exists()) {
            runCatching { meta.delete() }
        }
    }

    fun listOrphanTorrentDirs(liveIds: Set<Long>): List<File> =
        torrentStagingRoot().listFiles()
            ?.filter { it.isDirectory && it.name != "_tmp" }
            ?.filter { dir ->
                val id = dir.name.toLongOrNull()
                id != null && id !in liveIds
            }
            ?: emptyList()

    fun delete(downloadId: Long) {
        val file = stagingFile(downloadId)
        if (file.exists() && !file.delete()) {
            RedactingLogger.w(TAG, "Could not delete staging file for $downloadId")
        }
        val remuxTmp = File(file.parentFile, "${file.name}.remux.tmp")
        if (remuxTmp.exists()) {
            runCatching { remuxTmp.delete() }
        }
        val remuxBackup = File(file.parentFile, "${file.name}.ts-backup")
        if (remuxBackup.exists()) {
            runCatching { remuxBackup.delete() }
        }
        val id3Tmp = File(file.parentFile, "${file.name}.id3tmp")
        if (id3Tmp.exists()) {
            runCatching { id3Tmp.delete() }
        }
        val mp4Tmp = File(file.parentFile, "${file.name}.mp4tmp")
        if (mp4Tmp.exists()) {
            runCatching { mp4Tmp.delete() }
        }
        val hlsState = File(spaceChecker.stagingDirectory(), "$downloadId.hls.state")
        if (hlsState.exists()) {
            runCatching { hlsState.delete() }
        }
        val hlsTempDir = File(spaceChecker.stagingDirectory(), "$downloadId.hls.tmp")
        if (hlsTempDir.exists()) {
            runCatching { hlsTempDir.deleteRecursively() }
        }
        deleteTorrentStaging(downloadId)
    }

    data class StagedFileInfo(
        val file: File,
        val downloadId: Long,
        val isOrphan: Boolean
    )

    fun listStagedFiles(liveIds: Set<Long>): List<StagedFileInfo> =
        spaceChecker.stagingDirectory().listFiles()
            ?.filter { it.name.endsWith(".part") }
            ?.mapNotNull { file ->
                val id = file.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
                StagedFileInfo(file, id, isOrphan = id !in liveIds)
            }
            ?: emptyList()

    fun listOrphans(liveIds: Set<Long>): List<File> =
        listStagedFiles(liveIds).filter { it.isOrphan }.map { it.file }

    fun listOrphanHlsArtifacts(liveIds: Set<Long>): List<File> =
        spaceChecker.stagingDirectory().listFiles()
            ?.filter { file ->
                val name = file.name
                when {
                    name.endsWith(".hls.tmp") -> {
                        val id = name.removeSuffix(".hls.tmp").toLongOrNull()
                        id != null && id !in liveIds
                    }
                    name.endsWith(".hls.state") || name.endsWith(".hls.state.tmp") -> {
                        val id = name.substringBefore(".hls.state").toLongOrNull()
                        id != null && id !in liveIds
                    }
                    else -> false
                }
            }
            ?: emptyList()

    fun listStaleHlsTempDirs(activeIds: Set<Long>): List<File> =
        spaceChecker.stagingDirectory().listFiles()
            ?.filter { file ->
                if (!file.isDirectory || !file.name.endsWith(".hls.tmp")) return@filter false
                val id = file.name.removeSuffix(".hls.tmp").toLongOrNull()
                id == null || id !in activeIds
            }
            ?: emptyList()

    fun privateCompletedDirectory(): File =
        File(spaceChecker.stagingDirectory().parentFile, "completed").apply { if (!exists()) mkdirs() }

    fun privateCompletedDirectory(
        category: FileCategory?,
        folderRoutingEnabled: Boolean
    ): File {
        val root = privateCompletedDirectory()
        if (!folderRoutingEnabled || category == null) return root
        val sub = File(root, CategoryFolderRouter.folderNameFor(category))
        if (!sub.exists()) sub.mkdirs()
        return if (sub.isDirectory) sub else root
    }

    fun resolveSafePrivateFile(
        rawFileName: String,
        category: FileCategory? = null,
        folderRoutingEnabled: Boolean = false
    ): File? {
        val safeName = FileNameSanitizer.sanitize(rawFileName)
        val baseDir = privateCompletedDirectory(category, folderRoutingEnabled).canonicalFile
        val candidate = File(baseDir, safeName).canonicalFile
        return if (candidate.parentFile == baseDir) candidate else null
    }

    fun findExistingPrivateFile(rawFileName: String, category: FileCategory? = null): File? {
        val safeName = FileNameSanitizer.sanitize(rawFileName)
        val root = privateCompletedDirectory().canonicalFile

        if (category != null) {
            val catDir = File(root, CategoryFolderRouter.folderNameFor(category)).canonicalFile
            val inCat = File(catDir, safeName).canonicalFile
            if (inCat.parentFile == catDir && inCat.exists()) return inCat
        }

        val inRoot = File(root, safeName).canonicalFile
        if (inRoot.parentFile == root && inRoot.exists()) return inRoot

        for (folder in CategoryFolderRouter.allFolderNames()) {
            val dir = File(root, folder).canonicalFile
            val f = File(dir, safeName).canonicalFile
            if (f.parentFile == dir && f.exists()) return f
        }
        return null
    }

    fun exportDirectory(): File =
        File(spaceChecker.stagingDirectory().parentFile, "exports").apply { if (!exists()) mkdirs() }
}

@Singleton
class Publisher @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "Publisher"
        private const val COPY_BUFFER_BYTES = 1024 * 1024
        private const val PROGRESS_EMIT_INTERVAL_MS = 250L
        private val tempSeq = AtomicLong(0L)
    }

    private val mutexes: MutableMap<String, Mutex> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Mutex>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Mutex>): Boolean =
                size > 16
        }
    )

    private fun mutexFor(treeUri: String): Mutex =
        synchronized(mutexes) { mutexes.getOrPut(treeUri) { Mutex() } }

    data class Plan(
        val targetUri: String,
        val tempName: String,
        val finalName: String,
        val overwrite: Boolean,
        val subFolderName: String? = null
    )

    private data class ResolvedName(val finalName: String, val overwrite: Boolean)

    suspend fun reserve(
        treeUri: String,
        desiredName: String,
        mimeType: String?,
        policy: DuplicatePolicy,
        category: FileCategory? = null,
        folderRoutingEnabled: Boolean = false
    ): AppResult<Plan> = mutexFor(treeUri).withLock {
        val rootTree = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            ?: return AppResult.Failure(AppError(ErrorClass.STORAGE, "tree_unavailable", "The download folder is not available."))
        if (!rootTree.canWrite()) {
            return AppResult.Failure(AppError(ErrorClass.STORAGE, "tree_readonly", "The download folder cannot be written to."))
        }

        val requestedSubFolder = if (folderRoutingEnabled && category != null) {
            CategoryFolderRouter.folderNameFor(category)
        } else {
            null
        }
        val (targetDir, activeSubFolder) = resolveTargetDirectory(rootTree, requestedSubFolder)

        val resolved = resolveName(targetDir, desiredName, policy)
            ?: return AppResult.Failure(AppError(ErrorClass.STORAGE, "name_skip", "A file with this name already exists."))

        val hasExtension = resolved.finalName.lastIndexOf('.') > 0
        val effectiveCreateMime = if (hasExtension) {
            "application/octet-stream"
        } else {
            mimeType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        }

        val seq = tempSeq.incrementAndGet()
        val tempName = ".udm_${System.currentTimeMillis()}_${seq}_${resolved.finalName}"
        val created = targetDir.createFile(effectiveCreateMime, tempName)
            ?: return AppResult.Failure(AppError(ErrorClass.STORAGE, "create_failed", "Could not create the file."))

        AppResult.Success(
            Plan(
                targetUri = created.uri.toString(),
                tempName = tempName,
                finalName = resolved.finalName,
                overwrite = resolved.overwrite,
                subFolderName = activeSubFolder
            )
        )
    }

    suspend fun commit(
        stagingFile: File,
        plan: Plan,
        treeUri: String,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true }
    ): AppResult<String> {
        val target = DocumentFile.fromSingleUri(context, Uri.parse(plan.targetUri))
            ?: return AppResult.Failure(AppError(ErrorClass.STORAGE, "target_lost", "The destination file was lost."))
        var backupUri: Uri? = null
        try {
            if (!shouldContinue()) {
                runCatching { target.delete() }
                return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
            }
            // Stream copy runs outside the directory mutex so smaller files never stall behind huge copies.
            if (!writeFileToUri(stagingFile, target.uri, onProgress, shouldContinue)) {
                runCatching { target.delete() }
                return if (!shouldContinue()) {
                    AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
                } else {
                    AppResult.Failure(AppError(ErrorClass.STORAGE, "open_out_failed", "Could not write to the destination."))
                }
            }

            if (!shouldContinue()) {
                runCatching { target.delete() }
                return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
            }

            val (renamedResult, fallbackUri) = mutexFor(treeUri).withLock {
                val rootTree = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
                val targetDir = rootTree?.let { resolveTargetDirectory(it, plan.subFolderName).first }

                if (plan.overwrite) {
                    val existing = targetDir?.findFile(plan.finalName)?.takeIf { it.uri != target.uri }
                    if (existing != null) {
                        val backupName = ".udm_bak_${System.currentTimeMillis()}_${tempSeq.incrementAndGet()}_${plan.finalName}"
                        val movedToBackup = runCatching {
                            DocumentsContract.renameDocument(context.contentResolver, existing.uri, backupName)
                        }.getOrNull()
                        if (movedToBackup != null) {
                            backupUri = movedToBackup
                        } else {
                            runCatching { existing.delete() }
                        }
                    }
                }

                val renamedUri: Uri? = runCatching {
                    DocumentsContract.renameDocument(
                        context.contentResolver,
                        target.uri,
                        plan.finalName
                    )
                }.onFailure { err ->
                    RedactingLogger.w(TAG, "renameDocument threw: ${err.javaClass.simpleName}")
                }.getOrNull()

                if (renamedUri != null) {
                    backupUri?.let { bak ->
                        runCatching { DocumentFile.fromSingleUri(context, bak)?.delete() }
                        backupUri = null
                    }
                    return@withLock AppResult.Success(renamedUri.toString()) to null
                }

                // Fallback for SAF providers that do not support DocumentsContract.renameDocument.
                val fallbackCreated = targetDir?.createFile("application/octet-stream", plan.finalName)
                null to fallbackCreated?.uri
            }

            if (renamedResult != null) {
                return renamedResult
            }

            if (fallbackUri != null && shouldContinue() &&
                writeFileToUri(stagingFile, fallbackUri, onProgress, shouldContinue)
            ) {
                runCatching { target.delete() }
                backupUri?.let { bak ->
                    runCatching { DocumentFile.fromSingleUri(context, bak)?.delete() }
                    backupUri = null
                }
                return AppResult.Success(fallbackUri.toString())
            }

            if (fallbackUri != null) {
                runCatching { DocumentFile.fromSingleUri(context, fallbackUri)?.delete() }
            }
            restoreBackupIfPresent(treeUri, backupUri, plan.finalName)
            backupUri = null
            runCatching { target.delete() }
            if (!shouldContinue()) {
                return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
            }
            RedactingLogger.e(TAG, "Rename and fallback create both failed; cleaning up temp target")
            return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "rename_failed", "Could not rename the file to its final name.")
            )
        } catch (e: Exception) {
            RedactingLogger.e(TAG, "Publish commit failed: ${e.javaClass.simpleName}")
            restoreBackupIfPresent(treeUri, backupUri, plan.finalName)
            runCatching { target.delete() }
            return AppResult.Failure(AppError(ErrorClass.STORAGE, "commit_failed", "Could not finish saving the file."))
        }
    }

    private suspend fun restoreBackupIfPresent(treeUri: String, backupUri: Uri?, finalName: String) {
        if (backupUri == null) return
        mutexFor(treeUri).withLock {
            runCatching {
                DocumentsContract.renameDocument(context.contentResolver, backupUri, finalName)
            }.onFailure { err ->
                RedactingLogger.w(TAG, "Could not restore overwrite backup: ${err.javaClass.simpleName}")
            }
        }
    }

    private fun resolveTargetDirectory(
        rootTree: DocumentFile,
        subFolderName: String?
    ): Pair<DocumentFile, String?> {
        if (subFolderName.isNullOrBlank()) return rootTree to null
        val existing = rootTree.findFile(subFolderName)
        if (existing != null && existing.isDirectory && existing.canWrite()) {
            return existing to subFolderName
        }
        val created = if (existing == null) {
            runCatching { rootTree.createDirectory(subFolderName) }.getOrNull()
        } else {
            null
        }
        return if (created != null && created.canWrite()) {
            created to subFolderName
        } else {
            RedactingLogger.w(TAG, "Subfolder '$subFolderName' unavailable; falling back to root tree")
            rootTree to null
        }
    }

    private fun writeFileToUri(
        source: File,
        destinationUri: Uri,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true }
    ): Boolean {
        if (!shouldContinue()) return false
        val total = source.length().coerceAtLeast(0L)
        onProgress?.invoke(0L, total)

        var aborted = false
        val zeroCopySuccess = runCatching {
            val (pfd, usedTruncate) = runCatching {
                context.contentResolver.openFileDescriptor(destinationUri, "wt")?.let { it to true }
            }.getOrNull() ?: context.contentResolver.openFileDescriptor(destinationUri, "w")?.let { it to false }
            ?: return@runCatching false
            pfd.use { descriptor ->
                FileInputStream(source).channel.use { srcChannel ->
                    FileOutputStream(descriptor.fileDescriptor).channel.use { dstChannel ->
                        if (!usedTruncate) {
                            runCatching { dstChannel.truncate(0L) }
                        }
                        var position = 0L
                        var lastEmitMs = SystemClock.elapsedRealtime()
                        val chunkBytes = 4L * 1024L * 1024L
                        while (position < total) {
                            if (!shouldContinue()) {
                                aborted = true
                                return@runCatching false
                            }
                            val transferred = srcChannel.transferTo(position, minOf(chunkBytes, total - position), dstChannel)
                            if (transferred <= 0L) break
                            position += transferred
                            if (onProgress != null && total > 0L) {
                                val now = SystemClock.elapsedRealtime()
                                if ((now - lastEmitMs) >= PROGRESS_EMIT_INTERVAL_MS) {
                                    lastEmitMs = now
                                    onProgress(position, total)
                                }
                            }
                        }
                        if (!shouldContinue()) {
                            aborted = true
                            return@runCatching false
                        }
                        if (position != total) return@runCatching false
                        runCatching { dstChannel.force(false) }
                        true
                    }
                }
            }
        }.getOrDefault(false)

        if (zeroCopySuccess) {
            onProgress?.invoke(total, total)
            return true
        }
        if (aborted || !shouldContinue()) {
            return false
        }

        val (out, usedTruncate) = openTruncatedOutputStream(destinationUri) ?: return false
        var copied = 0L
        var lastEmitMs = SystemClock.elapsedRealtime()
        out.use { stream ->
            if (!usedTruncate && stream is FileOutputStream) {
                runCatching { stream.channel.truncate(0L) }
            }
            FileInputStream(source).use { input ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    if (!shouldContinue()) return false
                    val read = input.read(buffer)
                    if (read == -1) break
                    stream.write(buffer, 0, read)
                    copied += read
                    if (onProgress != null && total > 0L) {
                        val now = SystemClock.elapsedRealtime()
                        if ((now - lastEmitMs) >= PROGRESS_EMIT_INTERVAL_MS) {
                            lastEmitMs = now
                            onProgress(copied, total)
                        }
                    }
                }
                if (!shouldContinue()) return false
                stream.flush()
                if (stream is FileOutputStream) {
                    runCatching { stream.fd.sync() }
                }
            }
        }
        if (copied != total) return false
        onProgress?.invoke(total, total)
        return true
    }

    private fun openTruncatedOutputStream(uri: Uri): Pair<OutputStream, Boolean>? =
        runCatching { context.contentResolver.openOutputStream(uri, "wt")?.let { it to true } }.getOrNull()
            ?: context.contentResolver.openOutputStream(uri, "w")?.let { it to false }

    @RequiresApi(Build.VERSION_CODES.Q)
    suspend fun publishToPublicDownloads(
        stagingFile: File,
        desiredName: String,
        mimeType: String?,
        policy: DuplicatePolicy,
        category: FileCategory? = null,
        folderRoutingEnabled: Boolean = false,
        onTargetCreated: (suspend (String) -> Unit)? = null,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true }
    ): AppResult<String> {
        if (!shouldContinue()) {
            return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
        }
        val safeName = FileNameSanitizer.sanitize(desiredName)
        val subFolder = if (folderRoutingEnabled && category != null) {
            CategoryFolderRouter.folderNameFor(category)
        } else {
            null
        }
        val relativePath = if (subFolder != null) {
            "${Environment.DIRECTORY_DOWNLOADS}/Tylos/$subFolder/"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/Tylos/"
        }
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"

        val insertResult = mutexFor("mediastore:$relativePath").withLock {
            val existingMap = listMediaStoreDisplayNames(relativePath)
            var stagedOverwrite = false
            val resolvedName = when {
                safeName !in existingMap -> safeName
                policy == DuplicatePolicy.SKIP -> {
                    return@withLock AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "name_skip", "A file with this name already exists.")
                    )
                }
                policy == DuplicatePolicy.OVERWRITE -> {
                    stagedOverwrite = true
                    buildTempMediaName(safeName)
                }
                else -> nextUniqueMediaName(safeName, existingMap.keys)
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, resolvedName)
                put(MediaStore.MediaColumns.MIME_TYPE, cleanMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val inserted = runCatching {
                context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            }.onFailure {
                RedactingLogger.e(TAG, "MediaStore insert failed: ${it.javaClass.simpleName}")
            }.getOrNull() ?: return@withLock AppResult.Failure(
                AppError(ErrorClass.STORAGE, "create_failed", "Could not create the file in Download/Tylos.")
            )
            AppResult.Success(inserted to stagedOverwrite)
        }
        if (insertResult is AppResult.Failure) return insertResult
        val (targetUri, stagedOverwrite) = (insertResult as AppResult.Success).value
        onTargetCreated?.invoke(targetUri.toString())

        return try {
            if (!shouldContinue()) {
                runCatching { context.contentResolver.delete(targetUri, null, null) }
                return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
            }
            if (!writeFileToUri(stagingFile, targetUri, onProgress, shouldContinue)) {
                runCatching { context.contentResolver.delete(targetUri, null, null) }
                return if (!shouldContinue()) {
                    AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
                } else {
                    AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "open_out_failed", "Could not write to Download/Tylos.")
                    )
                }
            }
            if (!shouldContinue()) {
                runCatching { context.contentResolver.delete(targetUri, null, null) }
                return AppResult.Failure(AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted."))
            }
            if (!stagedOverwrite) {
                val clearPending = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(targetUri, clearPending, null, null)
                AppResult.Success(targetUri.toString())
            } else {
                mutexFor("mediastore:$relativePath").withLock {
                    if (!shouldContinue()) {
                        runCatching { context.contentResolver.delete(targetUri, null, null) }
                        return@withLock AppResult.Failure(
                            AppError(ErrorClass.TRANSIENT, "publish_aborted", "Saving was interrupted.")
                        )
                    }
                    val targetId = runCatching { ContentUris.parseId(targetUri) }.getOrNull()
                    val currentMap = listMediaStoreDisplayNames(relativePath)
                    val existingId = currentMap[safeName]?.takeIf { it != targetId }
                    val finalDisplayName = if (existingId == null) {
                        safeName
                    } else {
                        val existingUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, existingId)
                        val deleted = runCatching {
                            context.contentResolver.delete(existingUri, null, null) > 0
                        }.getOrDefault(false)
                        if (deleted) safeName else nextUniqueMediaName(safeName, currentMap.keys)
                    }

                    val finalizeValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, finalDisplayName)
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    val updated = runCatching {
                        context.contentResolver.update(targetUri, finalizeValues, null, null)
                    }.getOrDefault(0)
                    if (updated > 0) {
                        AppResult.Success(targetUri.toString())
                    } else {
                        val fallbackName = nextUniqueMediaName(safeName, listMediaStoreDisplayNames(relativePath).keys)
                        val fallbackValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, fallbackName)
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        val fallbackUpdated = runCatching {
                            context.contentResolver.update(targetUri, fallbackValues, null, null)
                        }.getOrDefault(0)
                        if (fallbackUpdated > 0) {
                            AppResult.Success(targetUri.toString())
                        } else {
                            runCatching { context.contentResolver.delete(targetUri, null, null) }
                            AppResult.Failure(
                                AppError(ErrorClass.STORAGE, "commit_failed", "Could not finish saving the file.")
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            RedactingLogger.e(TAG, "MediaStore publish failed: ${e.javaClass.simpleName}")
            runCatching { context.contentResolver.delete(targetUri, null, null) }
            AppResult.Failure(
                AppError(ErrorClass.STORAGE, "commit_failed", "Could not finish saving the file.")
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun listMediaStoreDisplayNames(relativePath: String): Map<String, Long> = runCatching {
        val result = HashMap<String, Long>()
        val normalizedPath = if (relativePath.endsWith("/")) relativePath else "$relativePath/"
        val withoutSlash = normalizedPath.trimEnd('/')
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(normalizedPath, withoutSlash),
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
            val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            if (idIdx == -1 || nameIdx == -1) return@use
            while (cursor.moveToNext()) {
                if (!cursor.isNull(idIdx) && !cursor.isNull(nameIdx)) {
                    val name = cursor.getString(nameIdx)
                    if (!name.isNullOrBlank()) {
                        result[name] = cursor.getLong(idIdx)
                    }
                }
            }
        }
        result
    }.getOrDefault(emptyMap())
    private fun nextUniqueMediaName(safe: String, existingNames: Set<String>): String {
        var index = 1
        var candidate = FileNameSanitizer.withSuffix(safe, index)
        while (candidate in existingNames && index < 999) {
            index++
            candidate = FileNameSanitizer.withSuffix(safe, index)
        }
        return candidate
    }

    private fun buildTempMediaName(safeName: String): String {
        val seq = tempSeq.incrementAndGet()
        return FileNameSanitizer.sanitize("tylos_tmp_${System.currentTimeMillis()}_${seq}_$safeName")
    }

    fun cleanupInterrupted(targetUri: String?) {
        if (targetUri.isNullOrBlank()) return
        runCatching {
            val uri = Uri.parse(targetUri)
            if (uri.authority == MediaStore.AUTHORITY) {
                context.contentResolver.delete(uri, null, null)
            } else {
                DocumentFile.fromSingleUri(context, uri)?.takeIf { it.exists() }?.delete()
            }
        }.onFailure { RedactingLogger.w(TAG, "Interrupted-publish cleanup failed") }
    }

    private fun listChildDisplayNames(dir: DocumentFile): Set<String>? = runCatching {
        val docId = DocumentsContract.getDocumentId(dir.uri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(dir.uri, docId)
        val names = HashSet<String>()
        context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (idx == -1) return@runCatching null
            while (cursor.moveToNext()) {
                if (!cursor.isNull(idx)) {
                    cursor.getString(idx)?.let { names.add(it) }
                }
            }
            names
        }
    }.getOrNull()

    private fun resolveName(tree: DocumentFile, desired: String, policy: DuplicatePolicy): ResolvedName? {
        val safe = FileNameSanitizer.sanitize(desired)
        val existingNames = listChildDisplayNames(tree)
        val exists = if (existingNames != null) {
            safe in existingNames
        } else {
            tree.findFile(safe) != null
        }
        return when {
            !exists -> ResolvedName(safe, false)
            policy == DuplicatePolicy.OVERWRITE -> ResolvedName(safe, true)
            policy == DuplicatePolicy.SKIP -> null
            else -> {
                var index = 1
                var candidate = FileNameSanitizer.withSuffix(safe, index)
                if (existingNames != null) {
                    while (candidate in existingNames && index < 999) {
                        index++
                        candidate = FileNameSanitizer.withSuffix(safe, index)
                    }
                } else {
                    while (tree.findFile(candidate) != null && index < 999) {
                        index++
                        candidate = FileNameSanitizer.withSuffix(safe, index)
                    }
                }
                ResolvedName(candidate, false)
            }
        }
    }
}

@Singleton
class Sha256Verifier @Inject constructor(
    @ApplicationContext private val context: Context
) {
    fun hash(file: File): String = hashOrNull(file) { true }!!

    fun hashOrNull(file: File, shouldContinue: () -> Boolean): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (!shouldContinue()) return null
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        if (!shouldContinue()) return null
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun matches(file: File, expected: String): Boolean =
        hash(file).equals(expected.trim(), ignoreCase = true)

    fun hashUri(uriString: String): String? = runCatching {
        val uri = Uri.parse(uriString)
        if (uri.scheme == "file") {
            return hash(File(uri.path!!))
        }
        val digest = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        } ?: return null
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()
}

@Singleton
class ScopedTreePersistence @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "ScopedTree"
        private val RW = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }

    fun persist(treeUri: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(treeUri, RW)
        RedactingLogger.d(TAG, "Persisted tree permission for authority=${treeUri.authority}")
        true
    }.onFailure {
        RedactingLogger.w(TAG, "takePersistableUriPermission failed: ${it.javaClass.simpleName}")
    }.getOrDefault(false)

    fun release(treeUri: Uri) {
        runCatching { context.contentResolver.releasePersistableUriPermission(treeUri, RW) }
    }

    fun isGranted(treeUri: String): Boolean {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
        } else true
    }

    fun grantedTrees(): List<Uri> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
        context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .map { it.uri }
    } else emptyList()
}

@Singleton
class DestinationValidator @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "DestValidate"
    }

    sealed interface Result {
        data class Valid(val treeUri: Uri) : Result
        data object NotWritable : Result
        data object ForbiddenRoot : Result
        data object ProviderUnavailable : Result
    }

    fun validate(treeUri: Uri): Result {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: treeUri.lastPathSegment
            ?: ""
        val normalized = docId.lowercase(Locale.US)
        if (normalized == "primary:" ||
            normalized == "primary:download" ||
            normalized == "primary:downloads"
        ) {
            RedactingLogger.w(TAG, "Blocked forbidden root selection")
            return Result.ForbiddenRoot
        }

        val tree = runCatching {
            DocumentFile.fromTreeUri(context, treeUri)
        }.onFailure {
            RedactingLogger.w(TAG, "fromTreeUri threw: ${it.javaClass.simpleName}")
        }.getOrNull() ?: return Result.ProviderUnavailable

        return if (tree.canWrite()) Result.Valid(treeUri) else Result.NotWritable
    }
}

object FileProviderHelper {
    fun uriForFile(context: Context, file: File): Uri =
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
}

class MigrationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "MigrationWorker"
        const val UNIQUE_NAME = "pre_onboarding_migration"

        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<MigrationWorker>().build()
            )
        }
    }

    override suspend fun doWork(): Result {
        val ep = EntryPointAccessors.fromApplication(applicationContext, WorkerEntryPoint::class.java)
        val settings = ep.settingsDataStore()
        val downloadDao = ep.downloadDao()
        val stagingManager = ep.stagingManager()
        val publisher = ep.publisher()

        val appSettings = settings.settings.first()
        val treeUri = appSettings.defaultDestinationTreeUri ?: run {
            RedactingLogger.w(TAG, "No destination tree set; migration skipped")
            return Result.failure()
        }

        val rows = downloadDao.findCompletedInPrivateStorage()
        if (rows.isEmpty()) {
            settings.setSafOnboardingDone(true)
            return Result.success()
        }
        RedactingLogger.d(TAG, "Migrating ${rows.size} completed files to SAF tree")
        var failed = 0
        for (row in rows) {
            if (row.publishTargetUri?.startsWith("content://") == true) {
                continue
            }
            val stagingFile = stagingManager.stagingFile(row.id).takeIf { it.exists() }
            val completedFile = stagingManager.findExistingPrivateFile(row.fileName, row.category)
            val uriFile = row.publishTargetUri
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?.takeIf { it.scheme == "file" }
                ?.path
                ?.let { File(it) }
                ?.takeIf { it.exists() }

            val file = stagingFile ?: completedFile ?: uriFile
            if (file == null) {
                RedactingLogger.w(TAG, "No file found on disk for download ${row.id}; marking done")
                downloadDao.markMigratedToTree(row.id, treeUri, row.publishTargetUri)
                continue
            }

            downloadDao.updateFinalization(row.id, FinalizationState.PUBLISHING, null, null)
            val reserve = publisher.reserve(
                treeUri = treeUri,
                desiredName = row.fileName,
                mimeType = row.mimeType,
                policy = DuplicatePolicy.SUFFIX,
                category = row.category,
                folderRoutingEnabled = appSettings.folderRoutingEnabled
            )
            if (reserve is AppResult.Failure) {
                RedactingLogger.w(TAG, "Reserve failed for ${row.id}: ${reserve.error.code}")
                downloadDao.updateFinalization(row.id, FinalizationState.STAGED, null, null)
                failed++
                continue
            }
            val plan = (reserve as AppResult.Success).value
            downloadDao.updateFinalization(row.id, FinalizationState.PUBLISHING, plan.targetUri, plan.tempName)
            when (val commit = publisher.commit(file, plan, treeUri)) {
                is AppResult.Success -> {
                    val marked = runCatching {
                        downloadDao.markMigratedToTree(row.id, treeUri, commit.value)
                    }.getOrDefault(0)
                    if (marked > 0) {
                        stagingManager.delete(row.id)
                        completedFile?.delete()
                        if (uriFile != null && uriFile != stagingFile && uriFile != completedFile) {
                            uriFile.delete()
                        }
                        RedactingLogger.d(TAG, "Migrated download ${row.id}")
                    } else {
                        publisher.cleanupInterrupted(commit.value)
                        downloadDao.updateFinalization(row.id, FinalizationState.STAGED, null, null)
                        RedactingLogger.w(TAG, "Migration DB commit failed for ${row.id}")
                        failed++
                    }
                }
                is AppResult.Failure -> {
                    publisher.cleanupInterrupted(plan.targetUri)
                    downloadDao.updateFinalization(row.id, FinalizationState.STAGED, null, null)
                    RedactingLogger.w(TAG, "Commit failed for ${row.id}: ${commit.error.code}")
                    failed++
                }
            }
        }

        settings.setSafOnboardingDone(failed == 0)
        return if (failed == 0) Result.success() else Result.retry()
    }
}