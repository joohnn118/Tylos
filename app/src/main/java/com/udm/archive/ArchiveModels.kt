package com.udm.archive

import com.udm.common.AppError
import com.udm.common.FileCategory
import com.udm.storage.FileNameSanitizer
import java.util.Locale

enum class ArchiveFormat(
    val badgeLabel: String,
    val isSupported: Boolean
) {
    ZIP("ZIP", true),
    SEVEN_Z("7Z", true),
    TAR("TAR", true),
    GZIP("GZ", true),
    TAR_GZ("TAR.GZ", true),
    XZ("XZ", true),
    TAR_XZ("TAR.XZ", true),
    RAR_UNSUPPORTED("RAR", false),
    UNKNOWN("ARCHIVE", false)
}

data class ArchiveSource(
    val uriString: String,
    val displayName: String,
    val sizeBytes: Long? = null,
    val mimeType: String? = null,
    val downloadId: Long? = null,
    val category: FileCategory? = null
)

data class ArchiveEntry(
    val rawPath: String,
    val normalizedPath: String,
    val name: String,
    val parentPath: String,
    val isDirectory: Boolean,
    val uncompressedSize: Long,
    val compressedSize: Long,
    val lastModifiedMs: Long? = null,
    val isEncrypted: Boolean = false
)

data class ArchiveInspection(
    val source: ArchiveSource,
    val format: ArchiveFormat,
    val entries: List<ArchiveEntry>,
    val fileCount: Int,
    val directoryCount: Int,
    val totalUncompressedBytes: Long,
    val totalCompressedBytes: Long,
    val hasEncryptedEntries: Boolean,
    val hasUnknownSizes: Boolean
)

sealed interface ExtractDestination {
    val createArchiveSubfolder: Boolean
    val customSubfolderName: String?

    data class SafTree(
        val treeUri: String,
        override val createArchiveSubfolder: Boolean = true,
        override val customSubfolderName: String? = null
    ) : ExtractDestination

    data class PrivateStorage(
        override val createArchiveSubfolder: Boolean = true,
        override val customSubfolderName: String? = null
    ) : ExtractDestination
}

enum class ExtractPhase {
    PREPARING,
    EXTRACTING,
    COMPLETED,
    CANCELLED,
    FAILED
}

data class ExtractProgress(
    val phase: ExtractPhase,
    val processedFiles: Int = 0,
    val totalFiles: Int = 0,
    val extractedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val currentEntryName: String = "",
    val skippedFiles: Int = 0,
    val destinationLabel: String = "",
    val error: AppError? = null
) {
    val fraction: Float?
        get() = when {
            phase == ExtractPhase.COMPLETED -> 1f
            totalBytes > 0L -> (extractedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            totalFiles > 0 -> (processedFiles.toFloat() / totalFiles.toFloat()).coerceIn(0f, 1f)
            else -> null
        }
}

data class ExtractResult(
    val extractedFiles: Int,
    val skippedFiles: Int,
    val extractedBytes: Long,
    val destinationLabel: String,
    val destinationUriOrPath: String
)

object ArchiveFormatDetector {
    private val ZIP_EXTENSIONS = setOf("zip", "jar", "epub", "cbz")
    private val SUPPORTED_SINGLE_EXTENSIONS = setOf("zip", "jar", "epub", "cbz", "7z", "tar", "gz", "tgz", "xz", "txz")
    private val SUPPORTED_MIMES = setOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/x-7z-compressed",
        "application/x-tar",
        "application/gzip",
        "application/x-gzip",
        "application/x-xz"
    )
    private val RAR_MIMES = setOf(
        "application/vnd.rar",
        "application/x-rar-compressed",
        "application/x-rar"
    )

    fun isSupportedArchiveFile(fileName: String, mimeType: String? = null): Boolean {
        val lower = fileName.trim().lowercase(Locale.US)
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tar.xz")) return true
        val ext = lower.substringAfterLast('.', "")
        if (ext in SUPPORTED_SINGLE_EXTENSIONS) return true
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        return cleanMime in SUPPORTED_MIMES
    }

    fun isRarFile(fileName: String, mimeType: String? = null): Boolean {
        val lower = fileName.trim().lowercase(Locale.US)
        if (lower.endsWith(".rar") || lower.endsWith(".cbr")) return true
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        return cleanMime in RAR_MIMES
    }

    fun isAnyKnownArchiveFile(fileName: String, mimeType: String? = null): Boolean =
        isSupportedArchiveFile(fileName, mimeType) || isRarFile(fileName, mimeType)

    fun detect(
        fileName: String,
        headerBytes: ByteArray,
        mimeType: String? = null
    ): ArchiveFormat {
        val lower = fileName.trim().lowercase(Locale.US)

        // 1. Magic-byte detection (most reliable regardless of file extension)
        if (matchesZipMagic(headerBytes)) return ArchiveFormat.ZIP
        if (matches7zMagic(headerBytes)) return ArchiveFormat.SEVEN_Z
        if (matchesRarMagic(headerBytes)) return ArchiveFormat.RAR_UNSUPPORTED
        if (matchesGzipMagic(headerBytes)) {
            return if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
                ArchiveFormat.TAR_GZ
            } else {
                ArchiveFormat.GZIP
            }
        }
        if (matchesXzMagic(headerBytes)) {
            return if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) {
                ArchiveFormat.TAR_XZ
            } else {
                ArchiveFormat.XZ
            }
        }
        if (matchesTarMagic(headerBytes)) return ArchiveFormat.TAR

        // 2. Fallback to filename & MIME type
        return when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> ArchiveFormat.TAR_XZ
            lower.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
            lower.endsWith(".tar") -> ArchiveFormat.TAR
            lower.endsWith(".gz") -> ArchiveFormat.GZIP
            lower.endsWith(".xz") -> ArchiveFormat.XZ
            lower.endsWith(".rar") || lower.endsWith(".cbr") -> ArchiveFormat.RAR_UNSUPPORTED
            lower.substringAfterLast('.', "") in ZIP_EXTENSIONS -> ArchiveFormat.ZIP
            else -> when (mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US)) {
                "application/zip", "application/x-zip-compressed" -> ArchiveFormat.ZIP
                "application/x-7z-compressed" -> ArchiveFormat.SEVEN_Z
                "application/x-tar" -> ArchiveFormat.TAR
                "application/gzip", "application/x-gzip" -> ArchiveFormat.GZIP
                "application/x-xz" -> ArchiveFormat.XZ
                "application/vnd.rar", "application/x-rar-compressed", "application/x-rar" ->
                    ArchiveFormat.RAR_UNSUPPORTED
                else -> ArchiveFormat.UNKNOWN
            }
        }
    }

    fun archiveStemName(fileName: String): String {
        val clean = FileNameSanitizer.sanitize(fileName)
        val lower = clean.lowercase(Locale.US)
        val stripped = when {
            lower.endsWith(".tar.gz") && clean.length > 7 -> clean.dropLast(7)
            lower.endsWith(".tar.xz") && clean.length > 7 -> clean.dropLast(7)
            else -> {
                val dot = clean.lastIndexOf('.')
                if (dot > 0) clean.substring(0, dot) else clean
            }
        }
        return FileNameSanitizer.sanitize(stripped.ifBlank { "extracted" })
    }

    fun singleCompressedInnerName(fileName: String, format: ArchiveFormat, headerName: String? = null): String {
        if (!headerName.isNullOrBlank()) {
            val sanitizedHeader = FileNameSanitizer.sanitize(headerName)
            if (sanitizedHeader.isNotBlank() && sanitizedHeader != "download") {
                return sanitizedHeader
            }
        }
        val clean = FileNameSanitizer.sanitize(fileName)
        val lower = clean.lowercase(Locale.US)
        val stripped = when (format) {
            ArchiveFormat.GZIP -> if (lower.endsWith(".gz") && clean.length > 3) clean.dropLast(3) else "$clean.out"
            ArchiveFormat.XZ -> if (lower.endsWith(".xz") && clean.length > 3) clean.dropLast(3) else "$clean.out"
            else -> "$clean.out"
        }
        return FileNameSanitizer.sanitize(stripped)
    }

    private fun matchesZipMagic(b: ByteArray): Boolean =
        b.size >= 4 &&
                b[0] == 0x50.toByte() &&
                b[1] == 0x4B.toByte() &&
                ((b[2] == 0x03.toByte() && b[3] == 0x04.toByte()) ||
                        (b[2] == 0x05.toByte() && b[3] == 0x06.toByte()) ||
                        (b[2] == 0x07.toByte() && b[3] == 0x08.toByte()))

    private fun matches7zMagic(b: ByteArray): Boolean =
        b.size >= 6 &&
                b[0] == 0x37.toByte() &&
                b[1] == 0x7A.toByte() &&
                b[2] == 0xBC.toByte() &&
                b[3] == 0xAF.toByte() &&
                b[4] == 0x27.toByte() &&
                b[5] == 0x1C.toByte()

    private fun matchesGzipMagic(b: ByteArray): Boolean =
        b.size >= 2 && b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()

    private fun matchesXzMagic(b: ByteArray): Boolean =
        b.size >= 6 &&
                b[0] == 0xFD.toByte() &&
                b[1] == 0x37.toByte() &&
                b[2] == 0x7A.toByte() &&
                b[3] == 0x58.toByte() &&
                b[4] == 0x5A.toByte() &&
                b[5] == 0x00.toByte()

    private fun matchesRarMagic(b: ByteArray): Boolean =
        b.size >= 7 &&
                b[0] == 0x52.toByte() &&
                b[1] == 0x61.toByte() &&
                b[2] == 0x72.toByte() &&
                b[3] == 0x21.toByte() &&
                b[4] == 0x1A.toByte() &&
                b[5] == 0x07.toByte()

    private fun matchesTarMagic(b: ByteArray): Boolean =
        b.size >= 262 &&
                b[257] == 'u'.code.toByte() &&
                b[258] == 's'.code.toByte() &&
                b[259] == 't'.code.toByte() &&
                b[260] == 'a'.code.toByte() &&
                b[261] == 'r'.code.toByte()
}
