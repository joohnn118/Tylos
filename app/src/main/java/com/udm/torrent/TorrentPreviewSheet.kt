package com.udm.torrent

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import com.udm.designsystem.UdmSwitch as Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.ByteFormat
import com.udm.common.ContextLocale
import com.udm.common.LocaleNumbers

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TorrentPreviewSheet(
    viewModel: TorrentViewModel
) {
    val mode by viewModel.sheetMode.collectAsState()
    if (mode is TorrentSheetMode.Closed) return

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = { viewModel.dismiss() },
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (val current = mode) {
                is TorrentSheetMode.LoadingMagnet -> LoadingMagnetContent(
                    state = current,
                    onStartDirect = { viewModel.startMagnetDirectly(current.magnetUri) },
                    onDismiss = { viewModel.dismiss() }
                )

                is TorrentSheetMode.LoadingFile -> LoadingFileContent(
                    onDismiss = { viewModel.dismiss() }
                )

                is TorrentSheetMode.Error -> ErrorContent(
                    state = current,
                    onStartDirect = current.fallbackMagnetUri?.let { uri ->
                        { viewModel.startMagnetDirectly(uri) }
                    },
                    onDismiss = { viewModel.dismiss() }
                )

                is TorrentSheetMode.Ready -> ReadyContent(
                    state = current,
                    viewModel = viewModel
                )

                TorrentSheetMode.Closed -> Unit
            }
        }
    }
}

@Composable
private fun LoadingMagnetContent(
    state: TorrentSheetMode.LoadingMagnet,
    onStartDirect: () -> Unit,
    onDismiss: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CircularProgressIndicator()
        Text(
            text = BidiText.auto(state.displayName),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = stringResource(R.string.torrent_loading_magnet),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (rememberIsVpnActive()) {
            TorrentVpnHintBanner()
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f)
            ) {
                Text(stringResource(R.string.common_cancel))
            }
            Button(
                onClick = onStartDirect,
                modifier = Modifier.weight(1.4f)
            ) {
                Text(
                    text = stringResource(R.string.torrent_start_without_waiting),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun LoadingFileContent(
    onDismiss: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CircularProgressIndicator()
        Text(
            text = stringResource(R.string.torrent_loading_file),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.common_cancel))
        }
    }
}

@Composable
private fun ErrorContent(
    state: TorrentSheetMode.Error,
    onStartDirect: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    val msgRes = when (state.code) {
        "invalid_magnet" -> R.string.torrent_error_invalid_magnet
        "torrent_invalid", "torrent_read_failed" -> R.string.torrent_error_invalid_file
        "magnet_timeout" -> R.string.torrent_error_timeout
        else -> R.string.torrent_error_generic
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(36.dp)
        )
        Text(
            text = stringResource(msgRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (state.code == "magnet_timeout" && rememberIsVpnActive()) {
            TorrentVpnHintBanner()
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f)
            ) {
                Text(stringResource(R.string.common_close))
            }
            if (onStartDirect != null) {
                Button(
                    onClick = onStartDirect,
                    modifier = Modifier.weight(1.4f)
                ) {
                    Text(
                        text = stringResource(R.string.torrent_start_without_waiting),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadyContent(
    state: TorrentSheetMode.Ready,
    viewModel: TorrentViewModel
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val nf = remember(locale) { LocaleNumbers.integer(locale) }
    val isEditing = state.editingDownloadId != null

    var dlInput by remember(state.editingDownloadId, state.preview.infoHash) {
        mutableStateOf(if (state.downloadLimitKbps > 0L) state.downloadLimitKbps.toString() else "")
    }
    var ulInput by remember(state.editingDownloadId, state.preview.infoHash) {
        mutableStateOf(if (state.uploadLimitKbps > 0L) state.uploadLimitKbps.toString() else "")
    }

    // Header
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(if (isEditing) R.string.torrent_edit_title else R.string.torrent_preview_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = BidiText.auto(state.preview.name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = { viewModel.dismiss() }) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close))
        }
    }

    // Warnings
    if (!isEditing && rememberIsVpnActive()) {
        TorrentVpnHintBanner()
    }
    if (state.spaceWarningAvailableBytes != null && state.spaceWarningRequiredBytes != null) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(
                    R.string.torrent_space_warning,
                    ByteFormat.format(state.spaceWarningAvailableBytes, locale),
                    ByteFormat.format(state.spaceWarningRequiredBytes, locale)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(10.dp)
            )
        }
    }

    if (state.duplicateExistingId != null) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.torrent_duplicate_warning),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { viewModel.confirm(acceptDuplicate = true) }) {
                    Text(stringResource(R.string.torrent_add_anyway))
                }
            }
        }
    }

    if (state.noFilesSelectedWarning) {
        Text(
            text = stringResource(R.string.torrent_no_files_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }

    // Scrollable file list & policy controls
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 430.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (state.files.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = stringResource(
                                R.string.torrent_files_header,
                                nf.format(state.selectedFileCount.toLong()),
                                nf.format(state.files.size.toLong())
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(
                                R.string.torrent_selected_size,
                                ByteFormat.format(state.selectedBytes, locale)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { viewModel.selectAllFiles(true) }) {
                            Text(stringResource(R.string.torrent_select_all))
                        }
                        TextButton(onClick = { viewModel.selectAllFiles(false) }) {
                            Text(stringResource(R.string.torrent_select_none))
                        }
                    }
                }
            }

            items(state.files, key = { it.index }) { file ->
                val isHighPriority = file.priority >= TorrentFileSelection.PRIORITY_HIGH
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(
                        alpha = if (file.selected) 0.45f else 0.18f
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { viewModel.toggleFile(file.index) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Checkbox(
                            checked = file.selected,
                            onCheckedChange = { viewModel.toggleFile(file.index) }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = BidiText.auto(file.name),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = ByteFormat.format(file.sizeBytes, locale),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FilterChip(
                            selected = file.selected && isHighPriority,
                            onClick = { viewModel.cycleFilePriority(file.index) },
                            leadingIcon = if (file.selected && isHighPriority) {
                                {
                                    Icon(
                                        imageVector = Icons.Default.Star,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            } else null,
                            label = {
                                Text(
                                    text = stringResource(
                                        if (isHighPriority) R.string.torrent_priority_high
                                        else R.string.torrent_priority_normal
                                    ),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }
                }
            }
        } else {
            item {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.torrent_metadata_pending_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.torrent_option_stop_seeding),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    Switch(
                        checked = state.stopSeedingOnComplete,
                        onCheckedChange = { viewModel.setStopSeedingOnComplete(it) }
                    )
                }

                if (!state.stopSeedingOnComplete) {
                    val ratioLabel = if (state.shareRatioLimit <= 0f) {
                        stringResource(R.string.torrent_option_share_ratio_unlimited)
                    } else {
                        BidiText.ltr("%.1fx".format(state.shareRatioLimit))
                    }
                    Text(
                        text = stringResource(R.string.torrent_option_share_ratio, ratioLabel),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val ratioPresets = remember { listOf(0.5f, 1.0f, 2.0f, 5.0f, 0f) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ratioPresets.forEach { preset ->
                            val selected = kotlin.math.abs(state.shareRatioLimit - preset) < 0.05f
                            FilterChip(
                                selected = selected,
                                onClick = { viewModel.setShareRatioLimit(preset) },
                                label = {
                                    Text(
                                        if (preset <= 0f) stringResource(R.string.torrent_option_share_ratio_unlimited)
                                        else BidiText.ltr("%.1fx".format(preset))
                                    )
                                }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.torrent_option_wifi_only),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    Switch(
                        checked = state.wifiOnlyOverride == true,
                        onCheckedChange = { viewModel.setWifiOnlyOverride(if (it) true else null) }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.torrent_option_sequential),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    Switch(
                        checked = state.sequentialDownload,
                        onCheckedChange = { viewModel.setSequentialDownload(it) }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        OutlinedTextField(
                            value = dlInput,
                            onValueChange = { raw ->
                                val digits = raw.filter { it.isDigit() }
                                dlInput = digits
                                viewModel.setDownloadLimitKbps(digits.toLongOrNull() ?: 0L)
                            },
                            label = {
                                Text(
                                    text = stringResource(R.string.torrent_option_download_limit),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = ulInput,
                            onValueChange = { raw ->
                                val digits = raw.filter { it.isDigit() }
                                ulInput = digits
                                viewModel.setUploadLimitKbps(digits.toLongOrNull() ?: 0L)
                            },
                            label = {
                                Text(
                                    text = stringResource(R.string.torrent_option_upload_limit),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(2.dp))

    // Footer Buttons
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = { viewModel.dismiss() },
            modifier = Modifier.weight(1f)
        ) {
            Text(stringResource(R.string.common_cancel))
        }
        Button(
            onClick = { viewModel.confirm() },
            enabled = !state.isSubmitting,
            modifier = Modifier.weight(1.4f)
        ) {
            Text(
                text = stringResource(
                    if (isEditing) R.string.torrent_action_save_changes else R.string.torrent_action_start
                )
            )
        }
    }
}

@Composable
private fun rememberIsVpnActive(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching false
            val active = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.getOrDefault(false)
    }
}

@Composable
private fun TorrentVpnHintBanner() {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(16.dp)
            )
            Text(
                text = stringResource(R.string.torrent_vpn_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

