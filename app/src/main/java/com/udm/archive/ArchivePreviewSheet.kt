package com.udm.archive

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.ByteFormat
import com.udm.common.ContextLocale
import com.udm.common.DuplicatePolicy
import com.udm.common.LatinText
import com.udm.common.LocaleNumbers
import com.udm.common.PercentFormat
import com.udm.designsystem.LivingStreamsProgress
import com.udm.designsystem.TylosTheme
import com.udm.designsystem.UdmCard
import com.udm.designsystem.UdmEmptyState
import com.udm.designsystem.UdmFileNameText
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArchivePreviewSheet(
    viewModel: ArchiveViewModel
) {
    val state by viewModel.uiState.collectAsState()
    if (!state.isOpen) return

    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showExtractOptions by rememberSaveable { mutableStateOf(false) }

    val destinationPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.onCustomDestinationPicked(uri)
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            if (!state.isExtracting) {
                viewModel.close()
            }
        },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.archive_preview_title),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                        state.inspection?.format?.let { format ->
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                            ) {
                                Text(
                                    text = LatinText.extension(format.badgeLabel),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    UdmFileNameText(
                        name = state.source?.displayName.orEmpty(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                IconButton(
                    onClick = { viewModel.close() },
                    enabled = !state.isExtracting
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.common_close)
                    )
                }
            }

            when {
                state.isInspecting -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = stringResource(R.string.archive_inspecting),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                state.inspectErrorCode != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            UdmEmptyState(
                                title = stringResource(R.string.archive_preview_title),
                                description = stringResource(archiveErrorMessageRes(state.inspectErrorCode)),
                                icon = Icons.Default.Warning
                            )
                            if (state.inspectErrorCode != "archive_rar_unsupported" &&
                                state.inspectErrorCode != "archive_password_required"
                            ) {
                                OutlinedButton(onClick = { viewModel.retryInspection() }) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.common_retry))
                                }
                            }
                        }
                    }
                }

                state.inspection != null -> {
                    val inspection = state.inspection!!
                    ArchiveSummaryChips(inspection = inspection, locale = locale)

                    if (inspection.hasEncryptedEntries) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.archive_encrypted_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }

                    // Search bar
                    OutlinedTextField(
                        value = state.searchQuery,
                        onValueChange = { viewModel.updateSearchQuery(it) },
                        placeholder = { Text(stringResource(R.string.archive_search_hint)) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = if (state.searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.action_clear),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else null,
                        singleLine = true,
                        enabled = !state.isExtracting,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    // Breadcrumb + Selection toolbar
                    if (state.searchQuery.isBlank()) {
                        ArchiveBreadcrumbRow(
                            currentFolder = state.currentFolder,
                            enabled = !state.isExtracting,
                            onNavigate = { viewModel.navigateToFolder(it) },
                            onNavigateUp = { viewModel.navigateUp() }
                        )
                    }

                    val nf = remember(locale) { LocaleNumbers.integer(locale) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val allSelected = inspection.fileCount > 0 &&
                                state.selectedFilePaths.size == inspection.fileCount
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                enabled = !state.isExtracting && inspection.fileCount > 0,
                                onClick = {
                                    if (allSelected) viewModel.clearSelection()
                                    else viewModel.selectAllFiles()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    stringResource(
                                        if (allSelected) R.string.archive_action_clear_selection
                                        else R.string.archive_action_select_all
                                    )
                                )
                            }
                            if (state.selectedFilePaths.isNotEmpty() && !allSelected) {
                                TextButton(
                                    enabled = !state.isExtracting,
                                    onClick = { viewModel.clearSelection() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(stringResource(R.string.archive_action_clear_selection))
                                }
                            }
                        }

                        TextButton(
                            enabled = !state.isExtracting,
                            onClick = { showExtractOptions = !showExtractOptions },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            val destSummary = if (state.usePrivateStorage || state.destinationLabel.isNullOrBlank()) {
                                stringResource(R.string.archive_destination_private)
                            } else {
                                state.destinationLabel!!
                            }
                            Text(
                                text = "${stringResource(R.string.archive_destination_label)}: ${BidiText.auto(destSummary)}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    if (showExtractOptions && !state.isExtracting) {
                        ArchiveOptionsCard(
                            state = state,
                            onPickSafFolder = {
                                destinationPicker.launch(
                                    state.destinationTreeUri?.let { Uri.parse(it) }
                                )
                            },
                            onUsePrivate = { viewModel.switchToPrivateStorage() },
                            onToggleSubfolder = { viewModel.setCreateArchiveSubfolder(it) },
                            onSelectDuplicatePolicy = { viewModel.setDuplicatePolicy(it) }
                        )
                    }

                    // Entries list
                    val displayedEntries = remember(inspection.entries, state.currentFolder, state.searchQuery) {
                        val query = state.searchQuery.trim()
                        if (query.isNotEmpty()) {
                            inspection.entries.filter { entry ->
                                !entry.isDirectory && (
                                        entry.name.contains(query, ignoreCase = true) ||
                                                entry.normalizedPath.contains(query, ignoreCase = true)
                                        )
                            }
                        } else {
                            inspection.entries.filter { it.parentPath == state.currentFolder }
                        }
                    }

                    val folderChildCounts = remember(inspection.entries) {
                        inspection.entries
                            .filter { it.parentPath.isNotEmpty() }
                            .groupingBy { it.parentPath }
                            .eachCount()
                    }

                    val folderDescendantFiles = remember(inspection.entries) {
                        val map = HashMap<String, MutableList<String>>()
                        for (entry in inspection.entries) {
                            if (entry.isDirectory) continue
                            var parent = entry.parentPath
                            while (parent.isNotEmpty()) {
                                map.getOrPut(parent) { ArrayList() }.add(entry.normalizedPath)
                                parent = parent.substringBeforeLast('/', "")
                            }
                        }
                        map
                    }

                    if (displayedEntries.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center
                        ) {
                            val emptyText = when {
                                inspection.fileCount == 0 && inspection.directoryCount == 0 ->
                                    stringResource(R.string.archive_empty_archive)
                                state.searchQuery.isNotBlank() ->
                                    stringResource(R.string.archive_empty_search)
                                else ->
                                    stringResource(R.string.archive_empty_folder)
                            }
                            Text(
                                text = emptyText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(bottom = 8.dp)
                        ) {
                            items(displayedEntries, key = { it.normalizedPath }) { entry ->
                                if (entry.isDirectory) {
                                    val descendants = folderDescendantFiles[entry.normalizedPath].orEmpty()
                                    val selectedCount = descendants.count { it in state.selectedFilePaths }
                                    val toggleState = when {
                                        descendants.isEmpty() || selectedCount == 0 -> ToggleableState.Off
                                        selectedCount == descendants.size -> ToggleableState.On
                                        else -> ToggleableState.Indeterminate
                                    }
                                    ArchiveDirectoryRow(
                                        entry = entry,
                                        itemCount = folderChildCounts[entry.normalizedPath] ?: 0,
                                        toggleState = toggleState,
                                        enabled = !state.isExtracting,
                                        nf = nf,
                                        onOpen = { viewModel.navigateToFolder(entry.normalizedPath) },
                                        onToggleSelect = { viewModel.toggleDirectorySelection(entry.normalizedPath) }
                                    )
                                } else {
                                    ArchiveFileRow(
                                        entry = entry,
                                        showRelativePath = state.searchQuery.isNotBlank(),
                                        selected = entry.normalizedPath in state.selectedFilePaths,
                                        enabled = !state.isExtracting,
                                        locale = locale,
                                        onToggleSelect = { viewModel.toggleFileSelection(entry) }
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    // Bottom extraction progress / result / action bar
                    ArchiveBottomActionArea(
                        state = state,
                        inspection = inspection,
                        locale = locale,
                        onExtractAll = { viewModel.extractAll() },
                        onExtractSelected = { viewModel.extractSelected() },
                        onCancelExtract = { viewModel.cancelExtraction() },
                        onDismissResult = { viewModel.clearExtractionFeedback() },
                        onCloseSheet = { viewModel.close() }
                    )

                    Spacer(Modifier.height(10.dp))
                }
            }
        }
    }
}

@Composable
private fun ArchiveSummaryChips(
    inspection: ArchiveInspection,
    locale: Locale
) {
    val nf = remember(locale) { LocaleNumbers.integer(locale) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SummaryStatBadge(
            text = stringResource(R.string.archive_stats_files, nf.format(inspection.fileCount.toLong()))
        )
        if (inspection.directoryCount > 0) {
            SummaryStatBadge(
                text = stringResource(R.string.archive_stats_folders, nf.format(inspection.directoryCount.toLong()))
            )
        }
        if (inspection.totalCompressedBytes > 0L) {
            SummaryStatBadge(
                text = stringResource(
                    R.string.archive_stats_compressed,
                    ByteFormat.format(inspection.totalCompressedBytes, locale)
                )
            )
        }
        if (inspection.totalUncompressedBytes > 0L) {
            SummaryStatBadge(
                text = stringResource(
                    R.string.archive_stats_uncompressed,
                    ByteFormat.format(inspection.totalUncompressedBytes, locale)
                )
            )
        }
    }
}

@Composable
private fun SummaryStatBadge(text: String) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun ArchiveBreadcrumbRow(
    currentFolder: String,
    enabled: Boolean,
    onNavigate: (String) -> Unit,
    onNavigateUp: () -> Unit
) {
    val segments = remember(currentFolder) {
        if (currentFolder.isBlank()) emptyList() else currentFolder.split('/')
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (segments.isNotEmpty()) {
            IconButton(
                onClick = onNavigateUp,
                enabled = enabled,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        FilterChip(
            selected = segments.isEmpty(),
            enabled = enabled,
            onClick = { onNavigate("") },
            label = { Text(stringResource(R.string.archive_root_label)) }
        )

        var cumulative = ""
        segments.forEachIndexed { idx, seg ->
            cumulative = if (cumulative.isEmpty()) seg else "$cumulative/$seg"
            val targetPath = cumulative
            Text(
                text = "/",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FilterChip(
                selected = idx == segments.lastIndex,
                enabled = enabled,
                onClick = { onNavigate(targetPath) },
                label = {
                    Text(
                        text = BidiText.auto(seg),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            )
        }
    }
}

@Composable
private fun ArchiveOptionsCard(
    state: ArchiveUiState,
    onPickSafFolder: () -> Unit,
    onUsePrivate: () -> Unit,
    onToggleSubfolder: (Boolean) -> Unit,
    onSelectDuplicatePolicy: (DuplicatePolicy) -> Unit
) {
    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.archive_destination_label),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                val destText = if (state.usePrivateStorage || state.destinationLabel.isNullOrBlank()) {
                    stringResource(R.string.archive_destination_private)
                } else {
                    BidiText.auto(state.destinationLabel)
                }
                Text(
                    text = destText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(
                    onClick = onPickSafFolder,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(stringResource(R.string.archive_action_change_folder))
                }
                if (!state.usePrivateStorage) {
                    TextButton(
                        onClick = onUsePrivate,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(stringResource(R.string.archive_action_use_private_storage))
                    }
                }
            }
        }

        state.destinationNoticeRes?.let { msgRes ->
            Text(
                text = stringResource(msgRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleSubfolder(!state.createArchiveSubfolder) },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = state.createArchiveSubfolder,
                onCheckedChange = onToggleSubfolder
            )
            Text(
                text = stringResource(R.string.archive_create_subfolder),
                style = MaterialTheme.typography.bodySmall
            )
        }

        Text(
            text = stringResource(R.string.archive_duplicate_policy_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DuplicatePolicy.entries.forEach { policy ->
                val labelRes = when (policy) {
                    DuplicatePolicy.SUFFIX -> R.string.duplicate_policy_suffix
                    DuplicatePolicy.OVERWRITE -> R.string.duplicate_policy_overwrite
                    DuplicatePolicy.SKIP -> R.string.duplicate_policy_skip
                }
                FilterChip(
                    selected = state.duplicatePolicy == policy,
                    onClick = { onSelectDuplicatePolicy(policy) },
                    label = { Text(stringResource(labelRes)) }
                )
            }
        }
    }
}

@Composable
private fun ArchiveDirectoryRow(
    entry: ArchiveEntry,
    itemCount: Int,
    toggleState: ToggleableState,
    enabled: Boolean,
    nf: java.text.NumberFormat,
    onOpen: () -> Unit,
    onToggleSelect: () -> Unit
) {
    val tokens = TylosTheme.tokens
    val primary = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(tokens.cardCornerRadius * 0.75f),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.24f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(tokens.cardCornerRadius * 0.75f))
            .clickable(enabled = enabled, onClick = onOpen)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TriStateCheckbox(
                state = toggleState,
                enabled = enabled,
                onClick = onToggleSelect
            )
            FolderGlyph(tint = primary)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = BidiText.auto(entry.name),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.archive_entry_folder_items, nf.format(itemCount.toLong())),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ArchiveFileRow(
    entry: ArchiveEntry,
    showRelativePath: Boolean,
    selected: Boolean,
    enabled: Boolean,
    locale: Locale,
    onToggleSelect: () -> Unit
) {
    val tokens = TylosTheme.tokens
    val ext = remember(entry.name) {
        entry.name.substringAfterLast('.', "")
            .takeIf { it.isNotBlank() && it.length <= 5 && entry.name.contains('.') }
            ?.uppercase(Locale.US)
            ?: "FILE"
    }
    Surface(
        shape = RoundedCornerShape(tokens.cardCornerRadius * 0.75f),
        color = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.24f)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(tokens.cardCornerRadius * 0.75f))
            .clickable(enabled = enabled, onClick = onToggleSelect)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Checkbox(
                checked = selected,
                enabled = enabled,
                onCheckedChange = { onToggleSelect() }
            )
            Box(
                modifier = Modifier
                    .size(width = 40.dp, height = 30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f))
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f),
                        RoundedCornerShape(8.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = LatinText.extension(ext),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 1
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = BidiText.auto(entry.name),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showRelativePath && entry.parentPath.isNotEmpty()) {
                    Text(
                        text = BidiText.ltr(entry.parentPath),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                val sizeLabel = if (entry.uncompressedSize >= 0L) {
                    ByteFormat.format(entry.uncompressedSize, locale)
                } else {
                    stringResource(R.string.archive_stats_unknown_size)
                }
                Text(
                    text = sizeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (entry.isEncrypted) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun FolderGlyph(tint: Color) {
    Canvas(modifier = Modifier.size(width = 36.dp, height = 28.dp)) {
        val w = size.width
        val h = size.height
        val r = CornerRadius(4.dp.toPx(), 4.dp.toPx())
        // Top folder tab
        drawRoundRect(
            color = tint.copy(alpha = 0.75f),
            topLeft = Offset(0f, 0f),
            size = Size(w * 0.48f, h * 0.36f),
            cornerRadius = r
        )
        // Main folder body
        drawRoundRect(
            color = tint.copy(alpha = 0.22f),
            topLeft = Offset(0f, h * 0.22f),
            size = Size(w, h * 0.78f),
            cornerRadius = r
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(0f, h * 0.22f),
            size = Size(w, h * 0.78f),
            cornerRadius = r,
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx())
        )
    }
}

@Composable
private fun ArchiveBottomActionArea(
    state: ArchiveUiState,
    inspection: ArchiveInspection,
    locale: Locale,
    onExtractAll: () -> Unit,
    onExtractSelected: () -> Unit,
    onCancelExtract: () -> Unit,
    onDismissResult: () -> Unit,
    onCloseSheet: () -> Unit
) {
    val nf = remember(locale) { LocaleNumbers.integer(locale) }

    when {
        state.isExtracting -> {
            val progress = state.extractProgress
            UdmCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val statusText = if (progress == null || progress.phase == ExtractPhase.PREPARING) {
                        stringResource(R.string.archive_extracting_preparing)
                    } else {
                        stringResource(
                            R.string.archive_extracting_progress,
                            nf.format(progress.processedFiles.toLong()),
                            nf.format(progress.totalFiles.toLong())
                        )
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    progress?.fraction?.let { f ->
                        Text(
                            text = PercentFormat.format(f, locale),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                LivingStreamsProgress(
                    fraction = progress?.fraction,
                    indicatorColor = MaterialTheme.colorScheme.primary,
                    segmentCount = 2
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        if (!progress?.currentEntryName.isNullOrBlank()) {
                            Text(
                                text = BidiText.auto(progress!!.currentEntryName),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (progress != null && (progress.extractedBytes > 0L || progress.totalBytes > 0L)) {
                            Text(
                                text = ByteFormat.formatProgress(
                                    progress.extractedBytes,
                                    progress.totalBytes.takeIf { it > 0L },
                                    locale
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(onClick = onCancelExtract) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            }
        }

        state.extractResult != null -> {
            val result = state.extractResult
            UdmCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        text = stringResource(R.string.archive_extract_done_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stringResource(
                        R.string.archive_extract_done_summary,
                        nf.format(result.extractedFiles.toLong()),
                        ByteFormat.format(result.extractedBytes, locale),
                        BidiText.auto(result.destinationLabel)
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                if (result.skippedFiles > 0) {
                    Text(
                        text = stringResource(
                            R.string.archive_extract_done_skipped,
                            nf.format(result.skippedFiles.toLong())
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismissResult) {
                        Text(stringResource(R.string.archive_action_extract_short))
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onCloseSheet) {
                        Text(stringResource(R.string.common_close))
                    }
                }
            }
        }

        else -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.extractCancelled) {
                    Text(
                        text = stringResource(R.string.archive_extract_cancelled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                state.extractErrorCode?.let { errCode ->
                    Text(
                        text = stringResource(archiveErrorMessageRes(errCode)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                val canExtract = inspection.fileCount > 0 && !inspection.hasEncryptedEntries
                val selectedCount = state.selectedFilePaths.size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (selectedCount > 0) {
                        FilledTonalButton(
                            onClick = onExtractSelected,
                            enabled = canExtract,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.archive_action_extract_selected,
                                    nf.format(selectedCount.toLong())
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Button(
                        onClick = onExtractAll,
                        enabled = canExtract,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = stringResource(R.string.archive_action_extract_all),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@StringRes
private fun archiveErrorMessageRes(code: String?): Int = when (code) {
    "archive_unreadable" -> R.string.archive_error_unreadable
    "archive_rar_unsupported" -> R.string.archive_error_rar_unsupported
    "archive_unsupported", "archive_unsupported_feature" -> R.string.archive_error_unsupported
    "archive_password_required" -> R.string.archive_error_password_required
    "archive_corrupt", "archive_unsafe" -> R.string.archive_error_corrupt
    "insufficient_space" -> R.string.archive_error_insufficient_space
    "tree_unavailable", "tree_readonly", "dest_create_failed" -> R.string.archive_error_destination
    else -> R.string.archive_error_generic
}
