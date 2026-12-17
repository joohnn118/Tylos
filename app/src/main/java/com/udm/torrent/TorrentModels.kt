package com.udm.torrent

import android.net.Uri
import kotlinx.serialization.Serializable
import java.util.Locale

enum class TorrentPhase {
    QUEUED,
    FETCHING_METADATA,
    CHECKING,
    DOWNLOADING,
    SEEDING,
    PUBLISHING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED;

    companion object {
        fun fromRaw(raw: String?): TorrentPhase =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: QUEUED
    }
}

enum class TorrentEncryptionMode {
    PREFER,
    FORCE,
    DISABLED;

    companion object {
        fun fromRaw(raw: String?): TorrentEncryptionMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: PREFER
    }
}

@Serializable
data class TorrentFileSelection(
    val index: Int,
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val selected: Boolean = true,
    val priority: Int = PRIORITY_NORMAL
) {
    companion object {
        const val PRIORITY_IGNORE = 0
        const val PRIORITY_NORMAL = 4
        const val PRIORITY_HIGH = 7
    }
}

data class TorrentPreview(
    val infoHash: String,
    val name: String,
    val totalSizeBytes: Long,
    val files: List<TorrentFileSelection>,
    val magnetUri: String? = null,
    val torrentFilePath: String? = null,
    val comment: String? = null,
    val creator: String? = null,
    val isPrivate: Boolean = false,
    val trackerCount: Int = 0,
    val metadataResolved: Boolean = true
)

data class TorrentAddOptions(
    val files: List<TorrentFileSelection> = emptyList(),
    val stopSeedingOnComplete: Boolean = true,
    val shareRatioLimit: Float = 1.0f,
    val downloadLimitBytesPerSec: Long = 0L,
    val uploadLimitBytesPerSec: Long = 0L,
    val wifiOnlyOverride: Boolean? = null,
    val sequentialDownload: Boolean = false
)

data class TorrentLiveState(
    val downloadId: Long,
    val infoHash: String,
    val phase: TorrentPhase,
    val downloadedBytes: Long = 0L,
    val selectedBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val downloadRateBytesPerSec: Long = 0L,
    val uploadRateBytesPerSec: Long = 0L,
    val seeders: Int = 0,
    val peers: Int = 0,
    val shareRatio: Float = 0f,
    val hasMetadata: Boolean = false,
    val errorMessage: String? = null
)

object MagnetUriParser {
    data class ParsedMagnet(
        val rawUri: String,
        val infoHashHex: String,
        val displayName: String?,
        val trackers: List<String>
    )

    private val HEX_40 = Regex("^[0-9a-fA-F]{40}$")
    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
    private val BASE32_32 = Regex("^[A-Za-z2-7]{32}$")

    fun isMagnetUri(input: String?): Boolean {
        val trimmed = input?.trim() ?: return false
        return trimmed.startsWith("magnet:?", ignoreCase = true)
    }

    fun parse(rawInput: String): ParsedMagnet? {
        val trimmed = rawInput.trim()
        if (!isMagnetUri(trimmed)) return null

        val query = trimmed.substringAfter("magnet:?", "")
        if (query.isBlank()) return null

        var btihHash: String? = null
        var btmhHash: String? = null
        var displayName: String? = null
        val trackers = mutableListOf<String>()

        query.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val eqIdx = pair.indexOf('=')
            val key = (if (eqIdx >= 0) pair.substring(0, eqIdx) else pair)
                .trim()
                .lowercase(Locale.US)
            val rawValue = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            val value = runCatching { Uri.decode(rawValue.replace('+', ' ')) }
                .getOrDefault(rawValue)
                .trim()

            when (key) {
                "xt" -> {
                    val lowerVal = value.lowercase(Locale.US)
                    if (lowerVal.startsWith("urn:btih:")) {
                        val candidate = value.substring(9).trim()
                        val normalized = normalizeBtih(candidate)
                        if (normalized != null) btihHash = normalized
                    } else if (lowerVal.startsWith("urn:btmh:1220")) {
                        val candidate = value.substring(13).trim()
                        if (HEX_64.matches(candidate)) {
                            btmhHash = candidate.lowercase(Locale.US)
                        }
                    }
                }
                "dn" -> if (value.isNotBlank() && displayName == null) displayName = value
                "tr" -> if (value.isNotBlank()) trackers.add(value)
            }
        }

        val resolvedHash = btihHash ?: btmhHash?.take(40) ?: return null
        return ParsedMagnet(
            rawUri = trimmed,
            infoHashHex = resolvedHash,
            displayName = displayName,
            trackers = trackers.distinct()
        )
    }

    private fun normalizeBtih(raw: String): String? {
        if (HEX_40.matches(raw)) return raw.lowercase(Locale.US)
        if (BASE32_32.matches(raw)) return decodeBase32ToHex(raw)
        return null
    }

    private fun decodeBase32ToHex(base32: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val upper = base32.uppercase(Locale.US)
        var buffer = 0
        var bitsLeft = 0
        val out = ByteArray(20)
        var outIndex = 0

        for (ch in upper) {
            val value = alphabet.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                if (outIndex < out.size) {
                    out[outIndex++] = ((buffer shr bitsLeft) and 0xFF).toByte()
                }
            }
        }
        if (outIndex != 20) return null
        return out.joinToString("") { "%02x".format(it) }
    }
}
