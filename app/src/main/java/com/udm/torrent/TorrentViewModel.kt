package com.udm.torrent

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udm.common.AppResult
import com.udm.data.DownloadDao
import com.udm.data.SettingsDataStore
import com.udm.data.TorrentDao
import com.udm.storage.StorageSpaceChecker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

sealed interface TorrentSheetMode {
    data object Closed : TorrentSheetMode
    data class LoadingMagnet(val magnetUri: String, val displayName: String) : TorrentSheetMode
    data class LoadingFile(val uri: Uri) : TorrentSheetMode
    data class Ready(
        val editingDownloadId: Long? = null,
        val preview: TorrentPreview,
        val files: List<TorrentFileSelection>,
        val stopSeedingOnComplete: Boolean,
        val shareRatioLimit: Float,
        val downloadLimitKbps: Long,
        val uploadLimitKbps: Long,
        val wifiOnlyOverride: Boolean?,
        val sequentialDownload: Boolean,
        val spaceWarningAvailableBytes: Long? = null,
        val spaceWarningRequiredBytes: Long? = null,
        val spaceWarningOnStaging: Boolean = true,
        val isSubmitting: Boolean = false,
        val duplicateExistingId: Long? = null,
        val noFilesSelectedWarning: Boolean = false
    ) : TorrentSheetMode {
        val selectedFileCount: Int get() = files.count { it.selected }
        val selectedBytes: Long get() = files.filter { it.selected }.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    }

    data class Error(
        val code: String,
        val fallbackMagnetUri: String? = null
    ) : TorrentSheetMode
}

sealed interface TorrentUiEvent {
    data class Added(val downloadId: Long) : TorrentUiEvent
    data class Updated(val downloadId: Long) : TorrentUiEvent
}

@HiltViewModel
class TorrentViewModel @Inject constructor(
    private val metadataResolver: TorrentMetadataResolver,
    private val addTorrentUseCase: AddTorrentUseCase,
    private val torrentRunner: TorrentTransferRunner,
    private val torrentDao: TorrentDao,
    private val downloadDao: DownloadDao,
    private val settingsDataStore: SettingsDataStore,
    private val spaceChecker: StorageSpaceChecker
) : ViewModel() {

    private val _sheetMode = MutableStateFlow<TorrentSheetMode>(TorrentSheetMode.Closed)
    val sheetMode: StateFlow<TorrentSheetMode> = _sheetMode.asStateFlow()

    private val _events = MutableSharedFlow<TorrentUiEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<TorrentUiEvent> = _events.asSharedFlow()

    private var activeLoadJob: Job? = null

    fun dismiss() {
        activeLoadJob?.cancel()
        activeLoadJob = null
        _sheetMode.value = TorrentSheetMode.Closed
    }

    fun openFromMagnet(magnetUri: String) {
        val parsed = MagnetUriParser.parse(magnetUri)
        if (parsed == null) {
            _sheetMode.value = TorrentSheetMode.Error(code = "invalid_magnet")
            return
        }

        activeLoadJob?.cancel()
        val displayName = parsed.displayName?.takeIf { it.isNotBlank() }
            ?: "torrent_${parsed.infoHashHex.take(10)}"
        _sheetMode.value = TorrentSheetMode.LoadingMagnet(
            magnetUri = parsed.rawUri,
            displayName = displayName
        )

        activeLoadJob = viewModelScope.launch {
            val appSettings = settingsDataStore.settings.first()
            when (val res = metadataResolver.resolveMagnet(parsed.rawUri, appSettings, timeoutSeconds = 35)) {
                is AppResult.Success -> {
                    _sheetMode.value = buildReadyState(
                        preview = res.value,
                        editingDownloadId = null,
                        destinationTreeUri = appSettings.defaultDestinationTreeUri,
                        stopSeedingOnComplete = appSettings.torrentStopSeedingOnComplete,
                        shareRatioLimit = appSettings.torrentShareRatioLimit,
                        downloadLimitKbps = appSettings.torrentDownloadSpeedLimitBytesPerSec / 1024L,
                        uploadLimitKbps = appSettings.torrentUploadSpeedLimitBytesPerSec / 1024L,
                        wifiOnlyOverride = null,
                        sequentialDownload = appSettings.torrentSequentialDownloadDefault
                    )
                }
                is AppResult.Failure -> {
                    _sheetMode.value = TorrentSheetMode.Error(
                        code = res.error.code,
                        fallbackMagnetUri = parsed.rawUri
                    )
                }
            }
        }
    }

    fun startMagnetDirectly(magnetUri: String, acceptDuplicate: Boolean = false) {
        activeLoadJob?.cancel()
        activeLoadJob = null

        viewModelScope.launch {
            val fallback = metadataResolver.buildFallbackMagnetPreview(magnetUri)
            if (fallback !is AppResult.Success) {
                _sheetMode.value = TorrentSheetMode.Error(code = "invalid_magnet")
                return@launch
            }
            val appSettings = settingsDataStore.settings.first()
            val options = TorrentAddOptions(
                files = emptyList(),
                stopSeedingOnComplete = appSettings.torrentStopSeedingOnComplete,
                shareRatioLimit = appSettings.torrentShareRatioLimit,
                downloadLimitBytesPerSec = appSettings.torrentDownloadSpeedLimitBytesPerSec,
                uploadLimitBytesPerSec = appSettings.torrentUploadSpeedLimitBytesPerSec,
                wifiOnlyOverride = null,
                sequentialDownload = appSettings.torrentSequentialDownloadDefault
            )
            when (val outcome = addTorrentUseCase.add(fallback.value, options, acceptDuplicate = acceptDuplicate)) {
                is AddTorrentUseCase.Outcome.Created -> {
                    _sheetMode.value = TorrentSheetMode.Closed
                    _events.tryEmit(TorrentUiEvent.Added(outcome.downloadId))
                }
                is AddTorrentUseCase.Outcome.DuplicateExists -> {
                    _sheetMode.value = buildReadyState(
                        preview = fallback.value,
                        editingDownloadId = null,
                        destinationTreeUri = appSettings.defaultDestinationTreeUri,
                        stopSeedingOnComplete = appSettings.torrentStopSeedingOnComplete,
                        shareRatioLimit = appSettings.torrentShareRatioLimit,
                        downloadLimitKbps = appSettings.torrentDownloadSpeedLimitBytesPerSec / 1024L,
                        uploadLimitKbps = appSettings.torrentUploadSpeedLimitBytesPerSec / 1024L,
                        wifiOnlyOverride = null,
                        sequentialDownload = appSettings.torrentSequentialDownloadDefault
                    ).copy(duplicateExistingId = outcome.existingDownloadId)
                }
                else -> {
                    _sheetMode.value = TorrentSheetMode.Error(code = "magnet_start_failed")
                }
            }
        }
    }

    fun openFromTorrentUri(uri: Uri) {
        activeLoadJob?.cancel()
        _sheetMode.value = TorrentSheetMode.LoadingFile(uri)

        activeLoadJob = viewModelScope.launch {
            val appSettings = settingsDataStore.settings.first()
            when (val res = metadataResolver.parseTorrentUri(uri)) {
                is AppResult.Success -> {
                    _sheetMode.value = buildReadyState(
                        preview = res.value,
                        editingDownloadId = null,
                        destinationTreeUri = appSettings.defaultDestinationTreeUri,
                        stopSeedingOnComplete = appSettings.torrentStopSeedingOnComplete,
                        shareRatioLimit = appSettings.torrentShareRatioLimit,
                        downloadLimitKbps = appSettings.torrentDownloadSpeedLimitBytesPerSec / 1024L,
                        uploadLimitKbps = appSettings.torrentUploadSpeedLimitBytesPerSec / 1024L,
                        wifiOnlyOverride = null,
                        sequentialDownload = appSettings.torrentSequentialDownloadDefault
                    )
                }
                is AppResult.Failure -> {
                    _sheetMode.value = TorrentSheetMode.Error(code = res.error.code)
                }
            }
        }
    }

    fun openEditorForDownload(downloadId: Long) {
        activeLoadJob?.cancel()
        activeLoadJob = viewModelScope.launch {
            val task = torrentDao.getByDownloadId(downloadId) ?: return@launch
            val download = downloadDao.getById(downloadId) ?: return@launch
            val appSettings = settingsDataStore.settings.first()

            var files = torrentRunner.decodeFileSelection(task.selectedFilesJson)
            if (files.isEmpty() && !task.torrentFilePath.isNullOrBlank()) {
                val parsed = metadataResolver.parseTorrentFile(File(task.torrentFilePath), task.magnetUri)
                if (parsed is AppResult.Success) {
                    files = parsed.value.files
                }
            }

            val preview = TorrentPreview(
                infoHash = task.infoHash,
                name = download.fileName,
                totalSizeBytes = task.totalTorrentBytes.takeIf { it > 0L } ?: (download.totalBytes ?: 0L),
                files = files,
                magnetUri = task.magnetUri,
                torrentFilePath = task.torrentFilePath,
                metadataResolved = files.isNotEmpty()
            )

            _sheetMode.value = buildReadyState(
                preview = preview,
                editingDownloadId = downloadId,
                destinationTreeUri = download.destinationTreeUri ?: appSettings.defaultDestinationTreeUri,
                stopSeedingOnComplete = task.stopSeedingOnComplete,
                shareRatioLimit = task.shareRatioLimit,
                downloadLimitKbps = task.downloadLimitBytesPerSec / 1024L,
                uploadLimitKbps = task.uploadLimitBytesPerSec / 1024L,
                wifiOnlyOverride = task.wifiOnlyOverride,
                sequentialDownload = task.sequentialDownload
            )
        }
    }

    fun toggleFile(index: Int) {
        updateReadyState { current ->
            val updatedFiles = current.files.map { file ->
                if (file.index == index) file.copy(selected = !file.selected) else file
            }
            recomputeSpaceWarning(current.copy(files = updatedFiles, noFilesSelectedWarning = false))
        }
    }

    fun cycleFilePriority(index: Int) {
        updateReadyState { current ->
            val updatedFiles = current.files.map { file ->
                if (file.index == index) {
                    val nextPriority = if (file.priority >= TorrentFileSelection.PRIORITY_HIGH) {
                        TorrentFileSelection.PRIORITY_NORMAL
                    } else {
                        TorrentFileSelection.PRIORITY_HIGH
                    }
                    file.copy(selected = true, priority = nextPriority)
                } else {
                    file
                }
            }
            recomputeSpaceWarning(current.copy(files = updatedFiles, noFilesSelectedWarning = false))
        }
    }

    fun selectAllFiles(select: Boolean) {
        updateReadyState { current ->
            val updatedFiles = current.files.map { it.copy(selected = select) }
            recomputeSpaceWarning(current.copy(files = updatedFiles, noFilesSelectedWarning = false))
        }
    }

    fun setStopSeedingOnComplete(enabled: Boolean) {
        updateReadyState { it.copy(stopSeedingOnComplete = enabled) }
    }

    fun setShareRatioLimit(ratio: Float) {
        updateReadyState { it.copy(shareRatioLimit = ratio.coerceIn(0f, 10f)) }
    }

    fun setDownloadLimitKbps(kbps: Long) {
        updateReadyState { it.copy(downloadLimitKbps = kbps.coerceAtLeast(0L)) }
    }

    fun setUploadLimitKbps(kbps: Long) {
        updateReadyState { it.copy(uploadLimitKbps = kbps.coerceAtLeast(0L)) }
    }

    fun setWifiOnlyOverride(wifiOnly: Boolean?) {
        updateReadyState { it.copy(wifiOnlyOverride = wifiOnly) }
    }

    fun setSequentialDownload(enabled: Boolean) {
        updateReadyState { it.copy(sequentialDownload = enabled) }
    }

    fun confirm(acceptDuplicate: Boolean = false) {
        val current = _sheetMode.value as? TorrentSheetMode.Ready ?: return
        if (current.isSubmitting) return

        if (current.files.isNotEmpty() && current.files.none { it.selected }) {
            _sheetMode.value = current.copy(noFilesSelectedWarning = true)
            return
        }

        _sheetMode.value = current.copy(
            isSubmitting = true,
            duplicateExistingId = null,
            noFilesSelectedWarning = false
        )

        viewModelScope.launch {
            val options = TorrentAddOptions(
                files = current.files,
                stopSeedingOnComplete = current.stopSeedingOnComplete,
                shareRatioLimit = current.shareRatioLimit,
                downloadLimitBytesPerSec = current.downloadLimitKbps.coerceAtLeast(0L) * 1024L,
                uploadLimitBytesPerSec = current.uploadLimitKbps.coerceAtLeast(0L) * 1024L,
                wifiOnlyOverride = current.wifiOnlyOverride,
                sequentialDownload = current.sequentialDownload
            )

            val editId = current.editingDownloadId
            if (editId != null) {
                val ok = addTorrentUseCase.updateExisting(editId, options)
                if (ok) {
                    _sheetMode.value = TorrentSheetMode.Closed
                    _events.tryEmit(TorrentUiEvent.Updated(editId))
                } else {
                    _sheetMode.value = current.copy(isSubmitting = false)
                }
                return@launch
            }

            when (val outcome = addTorrentUseCase.add(current.preview, options, acceptDuplicate = acceptDuplicate)) {
                is AddTorrentUseCase.Outcome.Created -> {
                    _sheetMode.value = TorrentSheetMode.Closed
                    _events.tryEmit(TorrentUiEvent.Added(outcome.downloadId))
                }
                is AddTorrentUseCase.Outcome.DuplicateExists -> {
                    _sheetMode.value = current.copy(
                        isSubmitting = false,
                        duplicateExistingId = outcome.existingDownloadId
                    )
                }
                is AddTorrentUseCase.Outcome.InsufficientSpace -> {
                    _sheetMode.value = current.copy(
                        isSubmitting = false,
                        spaceWarningAvailableBytes = outcome.availableBytes,
                        spaceWarningRequiredBytes = outcome.requiredBytes,
                        spaceWarningOnStaging = outcome.onStaging
                    )
                }
                AddTorrentUseCase.Outcome.NoFilesSelected -> {
                    _sheetMode.value = current.copy(
                        isSubmitting = false,
                        noFilesSelectedWarning = true
                    )
                }
                AddTorrentUseCase.Outcome.InvalidSource -> {
                    _sheetMode.value = TorrentSheetMode.Error(code = "torrent_invalid")
                }
            }
        }
    }

    private fun updateReadyState(transform: (TorrentSheetMode.Ready) -> TorrentSheetMode.Ready) {
        val current = _sheetMode.value as? TorrentSheetMode.Ready ?: return
        _sheetMode.value = transform(current)
    }

    private fun buildReadyState(
        preview: TorrentPreview,
        editingDownloadId: Long?,
        destinationTreeUri: String?,
        stopSeedingOnComplete: Boolean,
        shareRatioLimit: Float,
        downloadLimitKbps: Long,
        uploadLimitKbps: Long,
        wifiOnlyOverride: Boolean?,
        sequentialDownload: Boolean
    ): TorrentSheetMode.Ready {
        val base = TorrentSheetMode.Ready(
            editingDownloadId = editingDownloadId,
            preview = preview,
            files = preview.files,
            stopSeedingOnComplete = stopSeedingOnComplete,
            shareRatioLimit = shareRatioLimit,
            downloadLimitKbps = downloadLimitKbps,
            uploadLimitKbps = uploadLimitKbps,
            wifiOnlyOverride = wifiOnlyOverride,
            sequentialDownload = sequentialDownload
        )
        return recomputeSpaceWarning(base, destinationTreeUri)
    }

    private fun recomputeSpaceWarning(
        state: TorrentSheetMode.Ready,
        destinationTreeUri: String? = null
    ): TorrentSheetMode.Ready {
        val bytesNeeded = state.selectedBytes.takeIf { it > 0L } ?: state.preview.totalSizeBytes
        if (bytesNeeded <= 0L) {
            return state.copy(spaceWarningAvailableBytes = null, spaceWarningRequiredBytes = null)
        }
        return when (val verdict = spaceChecker.check(bytesNeeded, destinationTreeUri)) {
            StorageSpaceChecker.Verdict.Ok ->
                state.copy(spaceWarningAvailableBytes = null, spaceWarningRequiredBytes = null)
            is StorageSpaceChecker.Verdict.Insufficient ->
                state.copy(
                    spaceWarningAvailableBytes = verdict.availableBytes,
                    spaceWarningRequiredBytes = verdict.requiredBytes,
                    spaceWarningOnStaging = verdict.onStaging
                )
        }
    }
}
