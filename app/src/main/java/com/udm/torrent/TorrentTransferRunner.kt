package com.udm.torrent

import com.udm.common.AppDispatchers
import com.udm.common.AppError
import com.udm.common.AppResult
import com.udm.common.DownloadStatus
import com.udm.common.ErrorClass
import com.udm.common.FileCategory
import com.udm.common.FinalizationState
import com.udm.common.PauseReason
import com.udm.common.RedactingLogger
import com.udm.common.RequestedAction
import com.udm.common.ValidatorType
import com.udm.data.AppSettings
import com.udm.data.DownloadDao
import com.udm.data.DownloadEntity
import com.udm.data.SettingsDataStore
import com.udm.data.TorrentDao
import com.udm.data.TorrentTaskEntity
import com.udm.download.DataQuotaManager
import com.udm.download.ProgressAggregator
import com.udm.download.SmartScheduleController
import com.udm.network.CapabilityProber
import com.udm.network.ConnectivityObserver
import com.udm.storage.StagingManager
import com.udm.storage.StorageSpaceChecker
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

@Singleton
class TorrentTransferRunner @Inject constructor(
    private val downloadDao: DownloadDao,
    private val torrentDao: TorrentDao,
    private val settings: SettingsDataStore,
    private val connectivity: ConnectivityObserver,
    private val spaceChecker: StorageSpaceChecker,
    private val staging: StagingManager,
    private val aggregator: ProgressAggregator,
    private val dataQuotaManager: DataQuotaManager,
    private val smartScheduleController: SmartScheduleController,
    private val sessionManager: TorrentSessionManager,
    private val metadataResolver: TorrentMetadataResolver,
    private val torrentPublisher: TorrentPublisher,
    private val dispatchers: AppDispatchers
) {
    companion object {
        private const val TAG = "TorrentRunner"
        private const val POLL_INTERVAL_MS = 1_000L
        private const val RESUME_SAVE_INTERVAL_MS = 30_000L
        private const val METADATA_WAIT_TIMEOUT_MS = 120_000L
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    sealed interface RunOutcome {
        data class Completed(val primaryUri: String, val publishedCount: Int) : RunOutcome
        data class Paused(val reason: PauseReason) : RunOutcome
        data object Cancelled : RunOutcome
        data class Failed(val error: AppError) : RunOutcome
    }

    suspend fun run(
        downloadId: Long,
        leaseToken: String,
        initialEntity: DownloadEntity,
        initialTask: TorrentTaskEntity,
        appSettings: AppSettings,
        stopRequested: AtomicBoolean,
        quotaExceeded: AtomicBoolean,
        scheduleClosed: AtomicBoolean,
        leaseLost: AtomicBoolean
    ): RunOutcome = withContext(dispatchers.io) {
        var entity = initialEntity
        var task = initialTask

        val effectiveWifiOnly = task.wifiOnlyOverride ?: (appSettings.wifiOnlyEnabled || appSettings.torrentWifiOnly)
        if (!connectivity.isAllowedByPolicy(effectiveWifiOnly)) {
            return@withContext RunOutcome.Paused(PauseReason.NETWORK)
        }

        val filesDir = staging.torrentFilesDir(downloadId)
        val resumeFile = staging.torrentResumeFile(downloadId)
        val metaFile = staging.torrentMetaFile(downloadId)

        var selectedFiles = decodeFileSelection(task.selectedFilesJson)
        val expectedBytes = task.selectedBytes.takeIf { it > 0L } ?: entity.totalBytes
        val targetTree = entity.destinationTreeUri ?: appSettings.defaultDestinationTreeUri

        if (expectedBytes != null && expectedBytes > 0L) {
            val alreadyDownloaded = entity.downloadedBytes.coerceAtLeast(0L)
            if (spaceChecker.check(expectedBytes, targetTree, alreadyDownloaded) is StorageSpaceChecker.Verdict.Insufficient) {
                return@withContext RunOutcome.Failed(
                    AppError(ErrorClass.STORAGE, "no_space", "Not enough free space for this torrent.")
                )
            }
        }

        sessionManager.clearFinishSeedingRequest(downloadId)
        sessionManager.ensureStarted(appSettings)

        val torrentFile = task.torrentFilePath?.let { File(it) }?.takeIf { it.exists() }
            ?: metaFile.takeIf { it.exists() }

        val handle: TorrentHandle = if (torrentFile != null) {
            val ti = runCatching { TorrentInfo(torrentFile) }.getOrNull()
                ?: return@withContext RunOutcome.Failed(
                    AppError(ErrorClass.VALIDATION, "torrent_corrupt", "Could not read torrent metadata file.")
                )
            val priorities = buildPriorityArray(ti.numFiles(), selectedFiles)
            sessionManager.startFromTorrentInfo(
                torrentInfo = ti,
                saveDir = filesDir,
                resumeFile = resumeFile,
                priorities = priorities,
                sequential = task.sequentialDownload,
                appSettings = appSettings
            ) ?: return@withContext RunOutcome.Failed(
                AppError(ErrorClass.TRANSIENT, "torrent_start_failed", "Could not start torrent session.")
            )
        } else if (!task.magnetUri.isNullOrBlank()) {
            sessionManager.startFromMagnet(
                magnetUri = task.magnetUri,
                expectedHashHex = task.infoHash,
                saveDir = filesDir,
                resumeFile = resumeFile,
                sequential = task.sequentialDownload,
                appSettings = appSettings
            ) ?: return@withContext RunOutcome.Failed(
                AppError(ErrorClass.TRANSIENT, "magnet_start_failed", "Could not start magnet session.")
            )
        } else {
            return@withContext RunOutcome.Failed(
                AppError(ErrorClass.VALIDATION, "torrent_source_missing", "Neither magnet link nor .torrent file is available.")
            )
        }

        val infoHash = runCatching { handle.infoHash().toHex().lowercase() }.getOrDefault(task.infoHash)
        sessionManager.applyPerTorrentLimits(
            handle = handle,
            downloadLimitBytes = task.downloadLimitBytesPerSec,
            uploadLimitBytes = task.uploadLimitBytesPerSec
        )

        val network = connectivity.current().type
        aggregator.register(downloadId, leaseToken, entity.downloadedBytes.coerceAtLeast(0L), network)

        var lastTotalDownloadSample = -1L
        var lastTotalUploadSample = -1L
        var lastResumeSavedAt = System.currentTimeMillis()
        var metadataSynced = torrentFile != null && selectedFiles.isNotEmpty()
        var lastSelectionsJson = task.selectedFilesJson
        var lastPolicyUpdatedAt = task.updatedAt
        val startedAt = System.currentTimeMillis()
        var completedTransfer = false
        var pauseReason: PauseReason? = null
        var failureError: AppError? = null

        try {
            while (coroutineContext.isActive) {
                if (leaseLost.get()) {
                    pauseReason = PauseReason.SYSTEM
                    break
                }
                if (stopRequested.get()) {
                    val latestRow = downloadDao.getById(downloadId)
                    if (latestRow != null && latestRow.ownerToken != leaseToken && !latestRow.status.isTerminal) {
                        leaseLost.set(true)
                        pauseReason = PauseReason.SYSTEM
                        break
                    }
                    if (latestRow == null ||
                        latestRow.requestedAction == RequestedAction.CANCEL ||
                        latestRow.status == DownloadStatus.CANCELLED
                    ) {
                        return@withContext handleCancel(downloadId, infoHash)
                    }
                    pauseReason = when {
                        quotaExceeded.get() -> PauseReason.QUOTA_EXCEEDED
                        scheduleClosed.get() -> PauseReason.SCHEDULE_WINDOW
                        else -> PauseReason.USER
                    }
                    break
                }

                val liveSettings = settings.settings.first()
                val latestTask = torrentDao.getByDownloadId(downloadId) ?: task
                if (latestTask.updatedAt != lastPolicyUpdatedAt) {
                    lastPolicyUpdatedAt = latestTask.updatedAt
                    task = latestTask
                    sessionManager.applyPerTorrentLimits(
                        handle = handle,
                        downloadLimitBytes = task.downloadLimitBytesPerSec,
                        uploadLimitBytes = task.uploadLimitBytesPerSec
                    )
                    sessionManager.setSequentialDownload(handle, task.sequentialDownload)
                    if (task.selectedFilesJson != lastSelectionsJson) {
                        lastSelectionsJson = task.selectedFilesJson
                        selectedFiles = decodeFileSelection(task.selectedFilesJson)
                        val ti = runCatching { handle.torrentFile() }.getOrNull()
                        if (ti != null) {
                            val priorities = buildPriorityArray(ti.numFiles(), selectedFiles)
                            runCatching { handle.prioritizeFiles(priorities) }
                        }
                    }
                }
                val liveWifiOnly = task.wifiOnlyOverride ?: (liveSettings.wifiOnlyEnabled || liveSettings.torrentWifiOnly)
                if (!connectivity.isAllowedByPolicy(liveWifiOnly)) {
                    pauseReason = PauseReason.NETWORK
                    break
                }
                if (!entity.manualOverride && !smartScheduleController.isAllowedNow()) {
                    pauseReason = PauseReason.SCHEDULE_WINDOW
                    break
                }

                if (!handle.isValid) {
                    failureError = AppError(ErrorClass.TRANSIENT, "torrent_handle_lost", "Torrent handle became invalid.")
                    break
                }

                val alertErr = sessionManager.consumeErrorMessage(infoHash)
                if (alertErr != null) {
                    failureError = AppError(ErrorClass.TRANSIENT, "torrent_error", alertErr)
                    break
                }

                val status = runCatching { handle.status() }.getOrNull()
                if (status == null) {
                    delay(POLL_INTERVAL_MS)
                    continue
                }

                val errCode = runCatching { status.errorCode() }.getOrNull()
                if (errCode != null && errCode.isError) {
                    failureError = AppError(
                        ErrorClass.TRANSIENT,
                        "torrent_status_error",
                        errCode.message?.takeIf { it.isNotBlank() } ?: "Torrent transfer error."
                    )
                    break
                }

                val hasMetadata = runCatching { status.hasMetadata() }.getOrDefault(false)
                if (hasMetadata && !metadataSynced) {
                    val ti = runCatching { handle.torrentFile() }.getOrNull()
                    if (ti != null) {
                        sessionManager.triggerSaveResumeData(infoHash, resumeFile)
                        val preview = metadataResolver.buildPreview(
                            ti = ti,
                            savedTorrentFile = metaFile.takeIf { it.exists() },
                            magnetUri = task.magnetUri
                        )
                        val encodedFiles = encodeFileSelection(preview.files)
                        val totalWanted = preview.totalSizeBytes
                        val resolvedCategory = classifyTorrentCategory(preview.files, preview.name)

                        if (spaceChecker.check(totalWanted, targetTree) is StorageSpaceChecker.Verdict.Insufficient) {
                            failureError = AppError(ErrorClass.STORAGE, "no_space", "Not enough free space for this torrent.")
                            break
                        }

                        downloadDao.applyProbeResult(
                            id = downloadId,
                            totalBytes = totalWanted,
                            mimeType = "application/x-bittorrent",
                            fileName = preview.name,
                            finalUrl = task.magnetUri ?: entity.url,
                            supportsRange = true,
                            validatorType = ValidatorType.NONE,
                            eTag = null,
                            lastModified = null,
                            normalizedKey = "torrent:$infoHash",
                            category = resolvedCategory
                        )
                        torrentDao.upsert(
                            task.copy(
                                infoHash = infoHash,
                                torrentFilePath = metaFile.takeIf { it.exists() }?.absolutePath ?: task.torrentFilePath,
                                fastResumePath = resumeFile.absolutePath,
                                stagingDirPath = filesDir.absolutePath,
                                totalTorrentBytes = totalWanted,
                                selectedBytes = totalWanted,
                                selectedFilesJson = encodedFiles,
                                fileCount = preview.files.size,
                                selectedFileCount = preview.files.size,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                        entity = downloadDao.getById(downloadId) ?: entity
                        task = torrentDao.getByDownloadId(downloadId) ?: task
                        selectedFiles = preview.files
                        lastSelectionsJson = encodedFiles
                        metadataSynced = true
                    }
                } else if (!hasMetadata && (System.currentTimeMillis() - startedAt) > METADATA_WAIT_TIMEOUT_MS) {
                    val numPeers = runCatching { status.numPeers() }.getOrDefault(0)
                    if (numPeers == 0) {
                        RedactingLogger.w(TAG, "Magnet $infoHash still waiting for peers/metadata")
                    }
                }

                val wantedBytes = runCatching { status.totalWanted() }.getOrDefault(task.selectedBytes).coerceAtLeast(0L)
                val wantedDone = runCatching { status.totalWantedDone() }.getOrDefault(0L).coerceAtLeast(0L)
                val allTimeDown = runCatching { status.allTimeDownload() }.getOrDefault(wantedDone).coerceAtLeast(0L)
                val allTimeUp = runCatching { status.allTimeUpload() }.getOrDefault(0L).coerceAtLeast(0L)
                val dlRate = runCatching { status.downloadPayloadRate().toLong() }.getOrDefault(0L).coerceAtLeast(0L)
                val ulRate = runCatching { status.uploadPayloadRate().toLong() }.getOrDefault(0L).coerceAtLeast(0L)
                val seeds = runCatching { status.numSeeds() }.getOrDefault(0).coerceAtLeast(0)
                val peers = runCatching { status.numPeers() }.getOrDefault(0).coerceAtLeast(0)

                val downDelta = if (lastTotalDownloadSample >= 0L) (allTimeDown - lastTotalDownloadSample).coerceAtLeast(0L) else 0L
                val upDelta = if (lastTotalUploadSample >= 0L) (allTimeUp - lastTotalUploadSample).coerceAtLeast(0L) else 0L
                lastTotalDownloadSample = allTimeDown
                lastTotalUploadSample = allTimeUp

                val combinedDelta = (downDelta + upDelta).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (combinedDelta > 0) {
                    if (!dataQuotaManager.recordBytes(combinedDelta)) {
                        quotaExceeded.set(true)
                        pauseReason = PauseReason.QUOTA_EXCEEDED
                        break
                    }
                }

                aggregator.reportAbsolute(downloadId, wantedDone)

                val ltState = runCatching { status.state() }.getOrNull()
                val isDownloadDone = hasMetadata &&
                        (runCatching { status.isFinished }.getOrDefault(false) ||
                                runCatching { status.isSeeding }.getOrDefault(false) ||
                                ltState == TorrentStatus.State.FINISHED ||
                                ltState == TorrentStatus.State.SEEDING) &&
                        (wantedBytes > 0L && wantedDone >= wantedBytes)

                val shareRatio = if (wantedBytes > 0L) {
                    allTimeUp.toFloat() / wantedBytes.toFloat()
                } else {
                    0f
                }

                val phase = when {
                    isDownloadDone -> TorrentPhase.SEEDING
                    ltState == TorrentStatus.State.DOWNLOADING_METADATA -> TorrentPhase.FETCHING_METADATA
                    ltState == TorrentStatus.State.CHECKING_FILES ||
                            ltState == TorrentStatus.State.CHECKING_RESUME_DATA -> TorrentPhase.CHECKING
                    else -> TorrentPhase.DOWNLOADING
                }

                val now = System.currentTimeMillis()
                torrentDao.updateLiveStats(
                    downloadId = downloadId,
                    phase = phase.name,
                    uploadedBytes = allTimeUp,
                    downloadRate = dlRate,
                    uploadRate = ulRate,
                    seeders = seeds,
                    peers = peers,
                    updatedAt = now
                )
                sessionManager.publishLiveState(
                    TorrentLiveState(
                        downloadId = downloadId,
                        infoHash = infoHash,
                        phase = phase,
                        downloadedBytes = wantedDone,
                        selectedBytes = wantedBytes,
                        uploadedBytes = allTimeUp,
                        downloadRateBytesPerSec = dlRate,
                        uploadRateBytesPerSec = ulRate,
                        seeders = seeds,
                        peers = peers,
                        shareRatio = shareRatio,
                        hasMetadata = hasMetadata
                    )
                )

                if (isDownloadDone) {
                    val userRequestedFinish = sessionManager.consumeFinishSeedingRequest(downloadId)
                    val ratioReached = task.shareRatioLimit > 0f && shareRatio >= task.shareRatioLimit
                    if (task.stopSeedingOnComplete || userRequestedFinish || ratioReached) {
                        completedTransfer = true
                        break
                    }
                }

                if (now - lastResumeSavedAt >= RESUME_SAVE_INTERVAL_MS) {
                    sessionManager.triggerSaveResumeData(infoHash, resumeFile)
                    lastResumeSavedAt = now
                }

                delay(POLL_INTERVAL_MS)
            }
        } finally {
            withContext(NonCancellable) {
                if (!leaseLost.get()) {
                    if (!completedTransfer) {
                        sessionManager.pauseAndSaveResume(infoHash, resumeFile)
                    } else {
                        sessionManager.removeHandle(infoHash)
                    }
                    sessionManager.clearLiveState(downloadId)
                    sessionManager.stopSessionIfIdle()
                }
                dataQuotaManager.flushNow()
            }
        }
        if (leaseLost.get()) {
            return@withContext RunOutcome.Paused(PauseReason.SYSTEM)
        }
        if (failureError != null) {
            torrentDao.updatePhase(downloadId, TorrentPhase.FAILED.name, System.currentTimeMillis())
            return@withContext RunOutcome.Failed(failureError!!)
        }

        if (!completedTransfer) {
            val latestRow = downloadDao.getById(downloadId)
            if (latestRow != null && latestRow.ownerToken != leaseToken && !latestRow.status.isTerminal) {
                leaseLost.set(true)
                return@withContext RunOutcome.Paused(PauseReason.SYSTEM)
            }
            if (latestRow == null ||
                latestRow.requestedAction == RequestedAction.CANCEL ||
                latestRow.status == DownloadStatus.CANCELLED
            ) {
                return@withContext handleCancel(downloadId, infoHash)
            }
            torrentDao.updatePhase(downloadId, TorrentPhase.PAUSED.name, System.currentTimeMillis())
            return@withContext RunOutcome.Paused(pauseReason ?: PauseReason.USER)
        }

        publishCompletedTorrent(downloadId, leaseToken, entity, selectedFiles, leaseLost)
    }

    private suspend fun publishCompletedTorrent(
        downloadId: Long,
        leaseToken: String,
        entity: DownloadEntity,
        selectedFiles: List<TorrentFileSelection>,
        leaseLost: AtomicBoolean
    ): RunOutcome {
        aggregator.finalizeAndRemove(downloadId)
        if (leaseLost.get()) return RunOutcome.Paused(PauseReason.SYSTEM)

        val latest = downloadDao.getById(downloadId) ?: return RunOutcome.Cancelled
        if (latest.ownerToken != leaseToken && !latest.status.isTerminal) {
            leaseLost.set(true)
            return RunOutcome.Paused(PauseReason.SYSTEM)
        }
        if (latest.requestedAction == RequestedAction.CANCEL || latest.status == DownloadStatus.CANCELLED) {
            staging.deleteTorrentStaging(downloadId)
            staging.deleteTorrentMeta(downloadId)
            torrentDao.updatePhase(downloadId, TorrentPhase.CANCELLED.name, System.currentTimeMillis())
            return RunOutcome.Cancelled
        }

        val liveSettings = settings.settings.first()
        val treeUri = latest.destinationTreeUri ?: liveSettings.defaultDestinationTreeUri

        val movedToPublishing = downloadDao.casActiveStage(
            id = downloadId,
            from = DownloadStatus.ACTIVE,
            to = DownloadStatus.PUBLISHING,
            reason = PauseReason.NONE,
            token = leaseToken,
            now = System.currentTimeMillis()
        )
        if (movedToPublishing == 0) {
            val current = downloadDao.getById(downloadId)
            if (current != null && current.ownerToken != leaseToken) {
                leaseLost.set(true)
                return RunOutcome.Paused(PauseReason.SYSTEM)
            }
            return if (current == null || current.requestedAction == RequestedAction.CANCEL || current.status == DownloadStatus.CANCELLED) {
                RunOutcome.Cancelled
            } else {
                RunOutcome.Paused(PauseReason.USER)
            }
        }
        torrentDao.updatePhase(downloadId, TorrentPhase.PUBLISHING.name, System.currentTimeMillis())
        downloadDao.updateFinalizationForLease(downloadId, leaseToken, FinalizationState.PUBLISHING, null, null)

        val published = torrentPublisher.publish(
            downloadId = downloadId,
            torrentName = latest.fileName,
            category = latest.category,
            treeUri = treeUri,
            duplicatePolicy = liveSettings.duplicateFilePolicy,
            folderRoutingEnabled = liveSettings.folderRoutingEnabled,
            selectedFiles = selectedFiles
        )

        return when (published) {
            is AppResult.Success -> {
                val now = System.currentTimeMillis()
                val committed = downloadDao.casToCompletedPublishedForLease(
                    id = downloadId,
                    token = leaseToken,
                    finishedAt = now,
                    actualSha256 = null,
                    publishTargetUri = published.value.primaryUri
                )
                if (committed > 0) {
                    torrentDao.markPublished(downloadId, true, TorrentPhase.COMPLETED.name, now)
                    staging.deleteTorrentStaging(downloadId)
                    staging.deleteTorrentMeta(downloadId)
                    RunOutcome.Completed(published.value.primaryUri, published.value.publishedFileCount)
                } else {
                    val current = downloadDao.getById(downloadId)
                    if (current != null && current.ownerToken != leaseToken) {
                        leaseLost.set(true)
                        RunOutcome.Paused(PauseReason.SYSTEM)
                    } else if (current == null ||
                        current.requestedAction == RequestedAction.CANCEL ||
                        current.status == DownloadStatus.CANCELLED
                    ) {
                        RunOutcome.Cancelled
                    } else {
                        downloadDao.updateFinalizationForLease(downloadId, leaseToken, FinalizationState.STAGED, null, null)
                        torrentDao.updatePhase(downloadId, TorrentPhase.PAUSED.name, now)
                        RunOutcome.Paused(PauseReason.USER)
                    }
                }
            }
            is AppResult.Failure -> {
                downloadDao.updateFinalizationForLease(downloadId, leaseToken, FinalizationState.STAGED, null, null)
                val current = downloadDao.getById(downloadId)
                if (current != null && current.ownerToken != leaseToken) {
                    leaseLost.set(true)
                    RunOutcome.Paused(PauseReason.SYSTEM)
                } else {
                    torrentDao.updatePhase(downloadId, TorrentPhase.FAILED.name, System.currentTimeMillis())
                    RunOutcome.Failed(published.error)
                }
            }
        }
    }

    private suspend fun handleCancel(downloadId: Long, infoHash: String): RunOutcome {
        withContext(NonCancellable) {
            sessionManager.removeHandle(infoHash)
            sessionManager.clearLiveState(downloadId)
            staging.deleteTorrentStaging(downloadId)
            staging.deleteTorrentMeta(downloadId)
            torrentDao.updatePhase(downloadId, TorrentPhase.CANCELLED.name, System.currentTimeMillis())
        }
        return RunOutcome.Cancelled
    }

    fun decodeFileSelection(rawJson: String): List<TorrentFileSelection> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<TorrentFileSelection>>(rawJson) }.getOrDefault(emptyList())
    }

    fun encodeFileSelection(files: List<TorrentFileSelection>): String =
        runCatching { json.encodeToString(files) }.getOrDefault("")

    private fun buildPriorityArray(fileCount: Int, selections: List<TorrentFileSelection>): Array<Priority> {
        val map = selections.associateBy { it.index }
        return Array(fileCount.coerceAtLeast(0)) { index ->
            val item = map[index]
            when {
                item == null -> Priority.DEFAULT
                !item.selected || item.priority <= 0 -> Priority.IGNORE
                item.priority >= TorrentFileSelection.PRIORITY_HIGH -> Priority.TOP_PRIORITY
                else -> Priority.DEFAULT
            }
        }
    }

    private fun classifyTorrentCategory(
        files: List<TorrentFileSelection>,
        fallbackName: String
    ): FileCategory {
        val largest = files.filter { it.selected }.maxByOrNull { it.sizeBytes }
            ?: files.maxByOrNull { it.sizeBytes }
        val sampleName = largest?.name ?: fallbackName
        return CapabilityProber.classifyCategory(sampleName, null)
    }
}
