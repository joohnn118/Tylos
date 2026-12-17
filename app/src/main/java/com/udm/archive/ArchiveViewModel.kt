package com.udm.archive

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udm.R
import com.udm.common.AppDispatchers
import com.udm.common.AppResult
import com.udm.common.DuplicatePolicy
import com.udm.data.DownloadEntity
import com.udm.data.SettingsDataStore
import com.udm.storage.DestinationValidator
import com.udm.storage.ScopedTreePersistence
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class ArchiveUiState(
    val isOpen: Boolean = false,
    val source: ArchiveSource? = null,
    val isInspecting: Boolean = false,
    val inspection: ArchiveInspection? = null,
    val inspectErrorCode: String? = null,
    val currentFolder: String = "",
    val searchQuery: String = "",
    val selectedFilePaths: Set<String> = emptySet(),
    val destinationTreeUri: String? = null,
    val destinationLabel: String? = null,
    val usePrivateStorage: Boolean = false,
    val createArchiveSubfolder: Boolean = true,
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.SUFFIX,
    val isExtracting: Boolean = false,
    val extractProgress: ExtractProgress? = null,
    val extractResult: ExtractResult? = null,
    val extractCancelled: Boolean = false,
    val extractErrorCode: String? = null,
    @StringRes val destinationNoticeRes: Int? = null
)

@HiltViewModel
class ArchiveViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val archiveEngine: ArchiveEngine,
    private val settingsDataStore: SettingsDataStore,
    private val destinationValidator: DestinationValidator,
    private val treePersistence: ScopedTreePersistence,
    private val dispatchers: AppDispatchers
) : ViewModel() {

    private val _uiState = MutableStateFlow(ArchiveUiState())
    val uiState: StateFlow<ArchiveUiState> = _uiState.asStateFlow()

    private var inspectJob: Job? = null
    private var extractJob: Job? = null

    fun openForDownload(item: DownloadEntity) {
        inspectJob?.cancel()
        extractJob?.cancel()

        inspectJob = viewModelScope.launch {
            val currentSettings = settingsDataStore.settings.first()
            val defaultTree = currentSettings.defaultDestinationTreeUri
            val destLabel = resolveTreeDisplayName(defaultTree)

            _uiState.value = ArchiveUiState(
                isOpen = true,
                source = ArchiveSource(
                    uriString = item.publishTargetUri.orEmpty(),
                    displayName = item.fileName,
                    sizeBytes = item.totalBytes ?: item.downloadedBytes,
                    mimeType = item.mimeType,
                    downloadId = item.id,
                    category = item.category
                ),
                isInspecting = true,
                destinationTreeUri = defaultTree,
                destinationLabel = destLabel,
                usePrivateStorage = defaultTree.isNullOrBlank(),
                createArchiveSubfolder = true,
                duplicatePolicy = currentSettings.duplicateFilePolicy
            )

            val resolved = archiveEngine.resolveSource(item)
            if (resolved == null) {
                _uiState.update {
                    it.copy(
                        isInspecting = false,
                        inspectErrorCode = "archive_unreadable"
                    )
                }
                return@launch
            }

            _uiState.update { it.copy(source = resolved) }
            runInspection(resolved)
        }
    }

    fun retryInspection() {
        val source = _uiState.value.source ?: return
        if (source.uriString.isBlank()) return
        inspectJob?.cancel()
        inspectJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isInspecting = true,
                    inspectErrorCode = null,
                    inspection = null
                )
            }
            runInspection(source)
        }
    }

    private suspend fun runInspection(source: ArchiveSource) {
        when (val res = archiveEngine.inspect(source)) {
            is AppResult.Success -> {
                _uiState.update {
                    it.copy(
                        isInspecting = false,
                        inspection = res.value,
                        inspectErrorCode = null,
                        currentFolder = "",
                        searchQuery = "",
                        selectedFilePaths = emptySet()
                    )
                }
            }
            is AppResult.Failure -> {
                _uiState.update {
                    it.copy(
                        isInspecting = false,
                        inspection = null,
                        inspectErrorCode = res.error.code
                    )
                }
            }
        }
    }

    fun close() {
        inspectJob?.cancel()
        extractJob?.cancel()
        _uiState.value = ArchiveUiState()
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun navigateToFolder(folderPath: String) {
        _uiState.update { it.copy(currentFolder = folderPath) }
    }

    fun navigateUp() {
        _uiState.update { state ->
            if (state.currentFolder.isEmpty()) state
            else state.copy(currentFolder = state.currentFolder.substringBeforeLast('/', ""))
        }
    }

    fun toggleFileSelection(entry: ArchiveEntry) {
        if (entry.isDirectory) {
            toggleDirectorySelection(entry.normalizedPath)
            return
        }
        _uiState.update { state ->
            val next = if (entry.normalizedPath in state.selectedFilePaths) {
                state.selectedFilePaths - entry.normalizedPath
            } else {
                state.selectedFilePaths + entry.normalizedPath
            }
            state.copy(selectedFilePaths = next)
        }
    }

    fun toggleDirectorySelection(dirPath: String) {
        val inspection = _uiState.value.inspection ?: return
        val prefix = "$dirPath/"
        val descendantFiles = inspection.entries
            .asSequence()
            .filter { !it.isDirectory && it.normalizedPath.startsWith(prefix) }
            .map { it.normalizedPath }
            .toList()
        if (descendantFiles.isEmpty()) return

        _uiState.update { state ->
            val allSelected = descendantFiles.all { it in state.selectedFilePaths }
            val next = if (allSelected) {
                state.selectedFilePaths - descendantFiles.toSet()
            } else {
                state.selectedFilePaths + descendantFiles
            }
            state.copy(selectedFilePaths = next)
        }
    }

    fun selectAllFiles() {
        val inspection = _uiState.value.inspection ?: return
        val allFilePaths = inspection.entries
            .asSequence()
            .filter { !it.isDirectory }
            .map { it.normalizedPath }
            .toSet()
        _uiState.update { it.copy(selectedFilePaths = allFilePaths) }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedFilePaths = emptySet()) }
    }

    fun setCreateArchiveSubfolder(enabled: Boolean) {
        _uiState.update { it.copy(createArchiveSubfolder = enabled) }
    }

    fun setDuplicatePolicy(policy: DuplicatePolicy) {
        _uiState.update { it.copy(duplicatePolicy = policy) }
    }

    fun switchToPrivateStorage() {
        _uiState.update {
            it.copy(
                usePrivateStorage = true,
                destinationNoticeRes = null
            )
        }
    }

    fun onCustomDestinationPicked(uri: Uri) {
        viewModelScope.launch {
            when (destinationValidator.validate(uri)) {
                is DestinationValidator.Result.Valid -> {
                    val persisted = treePersistence.persist(uri)
                    if (persisted) {
                        val label = resolveTreeDisplayName(uri.toString())
                        _uiState.update {
                            it.copy(
                                destinationTreeUri = uri.toString(),
                                destinationLabel = label,
                                usePrivateStorage = false,
                                destinationNoticeRes = null
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(destinationNoticeRes = R.string.settings_destination_not_writable)
                        }
                    }
                }
                DestinationValidator.Result.ForbiddenRoot -> {
                    _uiState.update {
                        it.copy(destinationNoticeRes = R.string.settings_destination_forbidden)
                    }
                }
                DestinationValidator.Result.NotWritable,
                DestinationValidator.Result.ProviderUnavailable -> {
                    _uiState.update {
                        it.copy(destinationNoticeRes = R.string.settings_destination_not_writable)
                    }
                }
            }
        }
    }

    fun extractAll() {
        startExtraction(selectedOnly = false)
    }

    fun extractSelected() {
        if (_uiState.value.selectedFilePaths.isEmpty()) return
        startExtraction(selectedOnly = true)
    }

    fun cancelExtraction() {
        extractJob?.cancel()
    }

    fun clearExtractionFeedback() {
        _uiState.update {
            it.copy(
                extractResult = null,
                extractCancelled = false,
                extractErrorCode = null,
                extractProgress = null
            )
        }
    }

    private fun startExtraction(selectedOnly: Boolean) {
        val state = _uiState.value
        val source = state.source ?: return
        val inspection = state.inspection ?: return
        if (state.isExtracting) return

        val selectedPaths: Set<String>? = if (selectedOnly) state.selectedFilePaths else null
        val targetFiles = if (selectedPaths == null) {
            inspection.entries.filter { !it.isDirectory }
        } else {
            inspection.entries.filter { !it.isDirectory && it.normalizedPath in selectedPaths }
        }
        val expectedBytes = targetFiles.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
        val expectedCount = targetFiles.size

        val destination: ExtractDestination = if (!state.usePrivateStorage && !state.destinationTreeUri.isNullOrBlank()) {
            ExtractDestination.SafTree(
                treeUri = state.destinationTreeUri,
                createArchiveSubfolder = state.createArchiveSubfolder
            )
        } else {
            ExtractDestination.PrivateStorage(
                createArchiveSubfolder = state.createArchiveSubfolder
            )
        }

        extractJob?.cancel()
        extractJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isExtracting = true,
                    extractResult = null,
                    extractCancelled = false,
                    extractErrorCode = null,
                    extractProgress = ExtractProgress(
                        phase = ExtractPhase.PREPARING,
                        totalFiles = expectedCount,
                        totalBytes = expectedBytes
                    )
                )
            }

            try {
                val res = archiveEngine.extract(
                    source = source,
                    selectedPaths = selectedPaths,
                    destination = destination,
                    duplicatePolicy = state.duplicatePolicy,
                    expectedTotalBytes = expectedBytes,
                    expectedFileCount = expectedCount,
                    onProgress = { progress ->
                        _uiState.update { it.copy(extractProgress = progress) }
                    }
                )

                when (res) {
                    is AppResult.Success -> {
                        _uiState.update {
                            it.copy(
                                isExtracting = false,
                                extractResult = res.value,
                                extractErrorCode = null,
                                extractCancelled = false
                            )
                        }
                    }
                    is AppResult.Failure -> {
                        _uiState.update {
                            it.copy(
                                isExtracting = false,
                                extractResult = null,
                                extractErrorCode = res.error.code,
                                extractCancelled = false
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        isExtracting = false,
                        extractCancelled = true,
                        extractErrorCode = null
                    )
                }
            }
        }
    }

    private suspend fun resolveTreeDisplayName(treeUri: String?): String? {
        if (treeUri.isNullOrBlank()) return null
        return withContext(dispatchers.io) {
            runCatching {
                DocumentFile.fromTreeUri(context, Uri.parse(treeUri))?.name
            }.getOrNull()
        }
    }

    override fun onCleared() {
        inspectJob?.cancel()
        extractJob?.cancel()
        super.onCleared()
    }
}
