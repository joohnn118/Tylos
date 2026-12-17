package com.udm.torrent

import com.udm.common.AppDispatchers
import com.udm.common.DownloadPriority
import com.udm.common.DownloadStatus
import com.udm.common.FileCategory
import com.udm.common.PauseReason
import com.udm.common.ValidatorType
import com.udm.data.DownloadDao
import com.udm.data.DownloadEntity
import com.udm.data.DownloadRepository
import com.udm.data.HostLauncherRegistry
import com.udm.data.SettingsDataStore
import com.udm.data.TorrentDao
import com.udm.data.TorrentTaskEntity
import com.udm.network.CapabilityProber
import com.udm.storage.FileNameSanitizer
import com.udm.storage.StagingManager
import com.udm.storage.StorageSpaceChecker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.libtorrent4j.Priority
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AddTorrentUseCase @Inject constructor(
    private val downloadDao: DownloadDao,
    private val torrentDao: TorrentDao,
    private val repository: DownloadRepository,
    private val settings: SettingsDataStore,
    private val staging: StagingManager,
    private val spaceChecker: StorageSpaceChecker,
    private val hostLauncher: HostLauncherRegistry,
    private val sessionManager: TorrentSessionManager,
    private val torrentRunner: TorrentTransferRunner,
    private val dispatchers: AppDispatchers
) {
    sealed interface Outcome {
        data class Created(val downloadId: Long) : Outcome
        data class DuplicateExists(val existingDownloadId: Long) : Outcome
        data class InsufficientSpace(
            val availableBytes: Long,
            val requiredBytes: Long,
            val onStaging: Boolean
        ) : Outcome
        data object NoFilesSelected : Outcome
        data object InvalidSource : Outcome
    }

    suspend fun add(
        preview: TorrentPreview,
        options: TorrentAddOptions,
        destinationTreeUri: String? = null,
        acceptDuplicate: Boolean = false
    ): Outcome = withContext(dispatchers.io) {
        val normalizedHash = preview.infoHash.trim().lowercase(Locale.US)
        if (normalizedHash.length < 32) return@withContext Outcome.InvalidSource

        val filesList = if (options.files.isNotEmpty()) options.files else preview.files
        if (preview.metadataResolved && filesList.isNotEmpty() && filesList.none { it.selected }) {
            return@withContext Outcome.NoFilesSelected
        }

        if (!acceptDuplicate) {
            val existing = torrentDao.findByInfoHash(normalizedHash).firstOrNull { task ->
                val row = downloadDao.getById(task.downloadId)
                row != null && row.status != DownloadStatus.CANCELLED
            }
            if (existing != null) {
                return@withContext Outcome.DuplicateExists(existing.downloadId)
            }
        }

        val appSettings = settings.settings.first()
        val resolvedTreeUri = destinationTreeUri ?: appSettings.defaultDestinationTreeUri
        val selectedFiles = filesList.filter { it.selected }
        val selectedBytes = if (selectedFiles.isNotEmpty()) {
            selectedFiles.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        } else {
            preview.totalSizeBytes.coerceAtLeast(0L)
        }

        if (selectedBytes > 0L) {
            val spaceVerdict = spaceChecker.check(selectedBytes, resolvedTreeUri)
            if (spaceVerdict is StorageSpaceChecker.Verdict.Insufficient) {
                return@withContext Outcome.InsufficientSpace(
                    availableBytes = spaceVerdict.availableBytes,
                    requiredBytes = spaceVerdict.requiredBytes,
                    onStaging = spaceVerdict.onStaging
                )
            }
        }

        val safeName = FileNameSanitizer.sanitize(preview.name)
        val category = classifyCategory(selectedFiles, safeName)
        val displayUrl = preview.magnetUri ?: "magnet:?xt=urn:btih:$normalizedHash"
        val now = System.currentTimeMillis()

        // Insert DownloadEntity without starting the host yet so TorrentTaskEntity exists before DownloadEngine runs.
        val downloadId = repository.enqueue(
            entity = DownloadEntity(
                url = displayUrl,
                host = "torrent",
                path = "/$normalizedHash",
                fileName = safeName,
                mimeType = "application/x-bittorrent",
                category = category,
                status = DownloadStatus.QUEUED,
                pauseReason = PauseReason.NONE,
                priority = DownloadPriority.NORMAL,
                totalBytes = selectedBytes.takeIf { it > 0L },
                downloadedBytes = 0L,
                speedLimitBytesPerSec = options.downloadLimitBytesPerSec.coerceAtLeast(0L),
                connectionCount = 1,
                supportsRange = true,
                validatorType = ValidatorType.NONE,
                normalizedKey = "torrent:$normalizedHash",
                allowInsecureHttp = false,
                destinationTreeUri = resolvedTreeUri,
                isPrivate = false,
                createdAt = now
            ),
            startImmediately = false
        )

        var persistedTorrentPath: String? = null
        val sourceTorrentFile = preview.torrentFilePath?.let { File(it) }?.takeIf { it.exists() && it.isFile }
        if (sourceTorrentFile != null) {
            val metaTarget = staging.torrentMetaFile(downloadId)
            val copied = runCatching {
                metaTarget.parentFile?.mkdirs()
                sourceTorrentFile.copyTo(metaTarget, overwrite = true)
                true
            }.getOrDefault(false)
            if (copied) {
                persistedTorrentPath = metaTarget.absolutePath
            }
        }

        val encodedSelection = torrentRunner.encodeFileSelection(filesList)
        val taskEntity = TorrentTaskEntity(
            downloadId = downloadId,
            infoHash = normalizedHash,
            magnetUri = preview.magnetUri,
            torrentFilePath = persistedTorrentPath,
            fastResumePath = staging.torrentResumeFile(downloadId).absolutePath,
            stagingDirPath = staging.torrentFilesDir(downloadId).absolutePath,
            torrentPhase = if (preview.metadataResolved) TorrentPhase.QUEUED.name else TorrentPhase.FETCHING_METADATA.name,
            totalTorrentBytes = preview.totalSizeBytes.coerceAtLeast(0L),
            selectedBytes = selectedBytes,
            uploadedBytes = 0L,
            downloadRateBytesPerSec = 0L,
            uploadRateBytesPerSec = 0L,
            seeders = 0,
            peers = 0,
            selectedFilesJson = encodedSelection,
            fileCount = filesList.size,
            selectedFileCount = selectedFiles.size,
            stopSeedingOnComplete = options.stopSeedingOnComplete,
            shareRatioLimit = options.shareRatioLimit.coerceIn(0f, 10f),
            downloadLimitBytesPerSec = options.downloadLimitBytesPerSec.coerceAtLeast(0L),
            uploadLimitBytesPerSec = options.uploadLimitBytesPerSec.coerceAtLeast(0L),
            wifiOnlyOverride = options.wifiOnlyOverride,
            sequentialDownload = options.sequentialDownload,
            isPublished = false,
            updatedAt = now
        )
        torrentDao.upsert(taskEntity)
        hostLauncher.ensureHostRunning()
        Outcome.Created(downloadId)
    }

    suspend fun updateExisting(
        downloadId: Long,
        options: TorrentAddOptions
    ): Boolean = withContext(dispatchers.io) {
        val existingTask = torrentDao.getByDownloadId(downloadId) ?: return@withContext false
        val existingDownload = downloadDao.getById(downloadId) ?: return@withContext false

        val now = System.currentTimeMillis()
        if (options.files.isNotEmpty()) {
            val selected = options.files.filter { it.selected }
            if (selected.isEmpty()) return@withContext false

            val selectedBytes = selected.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val totalBytes = options.files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val encoded = torrentRunner.encodeFileSelection(options.files)

            torrentDao.updateFileSelection(
                downloadId = downloadId,
                selectedFilesJson = encoded,
                selectedBytes = selectedBytes,
                selectedFileCount = selected.size,
                totalTorrentBytes = totalBytes,
                fileCount = options.files.size,
                updatedAt = now
            )

            downloadDao.applyProbeResult(
                id = downloadId,
                totalBytes = selectedBytes.takeIf { it > 0L },
                mimeType = existingDownload.mimeType,
                fileName = existingDownload.fileName,
                finalUrl = existingDownload.finalUrl,
                supportsRange = existingDownload.supportsRange,
                validatorType = existingDownload.validatorType,
                eTag = existingDownload.eTag,
                lastModified = existingDownload.lastModified,
                normalizedKey = existingDownload.normalizedKey,
                category = classifyCategory(selected, existingDownload.fileName)
            )

            val priorities = Array(options.files.size) { index ->
                val item = options.files.firstOrNull { it.index == index }
                when {
                    item == null -> Priority.DEFAULT
                    !item.selected || item.priority <= 0 -> Priority.IGNORE
                    item.priority >= TorrentFileSelection.PRIORITY_HIGH -> Priority.TOP_PRIORITY
                    else -> Priority.DEFAULT
                }
            }
            sessionManager.applyPriorities(existingTask.infoHash, priorities)
        }

        torrentDao.updateTaskPolicy(
            downloadId = downloadId,
            stopSeedingOnComplete = options.stopSeedingOnComplete,
            shareRatioLimit = options.shareRatioLimit.coerceIn(0f, 10f),
            downloadLimitBytesPerSec = options.downloadLimitBytesPerSec.coerceAtLeast(0L),
            uploadLimitBytesPerSec = options.uploadLimitBytesPerSec.coerceAtLeast(0L),
            wifiOnlyOverride = options.wifiOnlyOverride,
            sequentialDownload = options.sequentialDownload,
            updatedAt = System.currentTimeMillis()
        )
        true
    }

    fun finishSeedingNow(downloadId: Long) {
        sessionManager.requestFinishSeeding(downloadId)
    }

    private fun classifyCategory(
        files: List<TorrentFileSelection>,
        fallbackName: String
    ): FileCategory {
        val largest = files.maxByOrNull { it.sizeBytes }
        return CapabilityProber.classifyCategory(largest?.name ?: fallbackName, null)
    }
}
