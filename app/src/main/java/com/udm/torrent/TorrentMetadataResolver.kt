package com.udm.torrent

import android.content.Context
import android.net.Uri
import com.udm.common.AppDispatchers
import com.udm.common.AppError
import com.udm.common.AppResult
import com.udm.common.ErrorClass
import com.udm.data.AppSettings
import com.udm.storage.FileNameSanitizer
import com.udm.storage.StagingManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import org.libtorrent4j.TorrentInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TorrentMetadataResolver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionManager: TorrentSessionManager,
    private val staging: StagingManager,
    private val dispatchers: AppDispatchers
) {
    companion object {
        private const val MAX_TORRENT_FILE_BYTES = 16 * 1024 * 1024
    }

    suspend fun parseTorrentUri(uri: Uri): AppResult<TorrentPreview> = withContext(dispatchers.io) {
        val bytes = readBoundedBytes(uri)
            ?: return@withContext AppResult.Failure(
                AppError(ErrorClass.VALIDATION, "torrent_read_failed", "Could not read the selected .torrent file.")
            )

        val tempDir = staging.torrentTempDir()
        val tempFile = File(tempDir, "import_${System.currentTimeMillis()}.torrent")
        return@withContext runCatching {
            tempFile.writeBytes(bytes)
            parseTorrentBytes(bytes = bytes, savedTorrentFile = tempFile, magnetUri = null)
        }.getOrElse {
            runCatching { tempFile.delete() }
            AppResult.Failure(
                AppError(ErrorClass.VALIDATION, "torrent_invalid", "The selected file is not a valid .torrent file.")
            )
        }
    }

    suspend fun parseTorrentFile(file: File, magnetUri: String? = null): AppResult<TorrentPreview> =
        withContext(dispatchers.io) {
            if (!file.exists() || !file.isFile) {
                return@withContext AppResult.Failure(
                    AppError(ErrorClass.STORAGE, "torrent_missing", "The .torrent file could not be found.")
                )
            }
            runCatching {
                val ti = TorrentInfo(file)
                AppResult.Success(buildPreview(ti, savedTorrentFile = file, magnetUri = magnetUri))
            }.getOrElse {
                AppResult.Failure(
                    AppError(ErrorClass.VALIDATION, "torrent_invalid", "Could not parse the .torrent metadata.")
                )
            }
        }

    fun parseTorrentBytes(
        bytes: ByteArray,
        savedTorrentFile: File? = null,
        magnetUri: String? = null
    ): AppResult<TorrentPreview> {
        return runCatching {
            val ti = TorrentInfo(bytes)
            AppResult.Success(buildPreview(ti, savedTorrentFile = savedTorrentFile, magnetUri = magnetUri))
        }.getOrElse {
            AppResult.Failure(
                AppError(ErrorClass.VALIDATION, "torrent_invalid", "Invalid torrent metadata.")
            )
        }
    }

    suspend fun resolveMagnet(
        magnetUri: String,
        appSettings: AppSettings,
        timeoutSeconds: Int = 35
    ): AppResult<TorrentPreview> = withContext(dispatchers.io) {
        val parsed = MagnetUriParser.parse(magnetUri)
            ?: return@withContext AppResult.Failure(
                AppError(ErrorClass.VALIDATION, "invalid_magnet", "Invalid magnet link.")
            )

        val rawBytes = sessionManager.fetchMagnetMetadata(
            magnetUri = parsed.rawUri,
            appSettings = appSettings,
            timeoutSeconds = timeoutSeconds
        ) ?: return@withContext AppResult.Failure(
            AppError(
                ErrorClass.TRANSIENT,
                "magnet_timeout",
                "Could not fetch torrent metadata in time. You can start directly without waiting."
            )
        )

        val tempDir = staging.torrentTempDir()
        val tempFile = File(tempDir, "magnet_${parsed.infoHashHex}.torrent")
        runCatching { tempFile.writeBytes(rawBytes) }

        parseTorrentBytes(
            bytes = rawBytes,
            savedTorrentFile = tempFile.takeIf { it.exists() },
            magnetUri = parsed.rawUri
        )
    }

    fun buildFallbackMagnetPreview(magnetUri: String): AppResult<TorrentPreview> {
        val parsed = MagnetUriParser.parse(magnetUri)
            ?: return AppResult.Failure(
                AppError(ErrorClass.VALIDATION, "invalid_magnet", "Invalid magnet link.")
            )
        val fallbackName = parsed.displayName
            ?.takeIf { it.isNotBlank() }
            ?.let { FileNameSanitizer.sanitize(it) }
            ?: "torrent_${parsed.infoHashHex.take(10)}"

        return AppResult.Success(
            TorrentPreview(
                infoHash = parsed.infoHashHex,
                name = fallbackName,
                totalSizeBytes = 0L,
                files = emptyList(),
                magnetUri = parsed.rawUri,
                torrentFilePath = null,
                trackerCount = parsed.trackers.size,
                metadataResolved = false
            )
        )
    }

    fun buildPreview(
        ti: TorrentInfo,
        savedTorrentFile: File? = null,
        magnetUri: String? = null
    ): TorrentPreview {
        val storage = ti.files()
        val count = ti.numFiles().coerceAtLeast(0)
        val entries = ArrayList<TorrentFileSelection>(count)
        for (i in 0 until count) {
            val rawPath = runCatching { storage.filePath(i) }.getOrNull().orEmpty()
            val rawName = runCatching { storage.fileName(i) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: rawPath.substringAfterLast('/').substringAfterLast('\\').ifBlank { "file_$i" }
            val size = runCatching { storage.fileSize(i) }.getOrDefault(0L).coerceAtLeast(0L)
            entries.add(
                TorrentFileSelection(
                    index = i,
                    path = rawPath.ifBlank { rawName },
                    name = FileNameSanitizer.sanitize(rawName),
                    sizeBytes = size,
                    selected = true,
                    priority = TorrentFileSelection.PRIORITY_NORMAL
                )
            )
        }

        val infoHash = ti.infoHash().toHex().lowercase(Locale.US)
        val name = ti.name().takeIf { !it.isNullOrBlank() }
            ?.let { FileNameSanitizer.sanitize(it) }
            ?: entries.firstOrNull()?.name
            ?: "torrent_${infoHash.take(10)}"

        return TorrentPreview(
            infoHash = infoHash,
            name = name,
            totalSizeBytes = ti.totalSize().coerceAtLeast(0L),
            files = entries,
            magnetUri = magnetUri,
            torrentFilePath = savedTorrentFile?.absolutePath,
            comment = null,
            creator = null,
            isPrivate = runCatching { ti.isPrivate }.getOrDefault(false),
            trackerCount = magnetUri?.let { MagnetUriParser.parse(it)?.trackers?.size } ?: 0,
            metadataResolved = true
        )
    }

    private fun readBoundedBytes(uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > MAX_TORRENT_FILE_BYTES) return null
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }.getOrNull()
}
