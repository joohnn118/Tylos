package com.udm.ui

import android.app.TimePickerDialog
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.udm.R
import com.udm.archive.ArchiveFormatDetector
import com.udm.capture.BatchParser
import com.udm.capture.BatchUrlExpander
import com.udm.capture.CategoryIndex
import com.udm.common.*
import com.udm.data.AppSettings
import com.udm.data.DownloadEntity
import com.udm.data.TorrentTaskEntity
import com.udm.designsystem.*
import com.udm.network.NetworkModule
import com.udm.storage.FileNameSanitizer
import com.udm.torrent.MagnetUriParser
import com.udm.torrent.TorrentLiveState
import com.udm.torrent.TorrentPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import androidx.compose.ui.res.painterResource

private data class DeleteDialogRequest(
    val items: List<DownloadEntity>,
    val isClearAll: Boolean
)
@Composable
private fun LiveDownloadDetailsHost(
    targetId: Long?,
    allDownloads: List<DownloadEntity>,
    settings: AppSettings,
    viewModel: TylosViewModel,
    onNavigateToBrowser: () -> Unit,
    onDismiss: () -> Unit
) {
    if (targetId == null) return
    val detail = allDownloads.firstOrNull { it.id == targetId }
    if (detail != null) {
        val destinationLabel = remember(detail.destinationTreeUri) {
            viewModel.resolveDestinationDisplayName(detail.destinationTreeUri)
        }
        val speedBps by remember(detail.id, viewModel) {
            viewModel.liveSpeeds.map { it[detail.id] ?: 0L }.distinctUntilChanged()
        }.collectAsState(initial = 0L)
        val liveDownloadedBytes by remember(detail.id, viewModel) {
            viewModel.liveBytes.map { it[detail.id] }.distinctUntilChanged()
        }.collectAsState(initial = null)

        DownloadDetailsSheet(
            item = detail,
            speedBps = speedBps,
            liveDownloadedBytes = liveDownloadedBytes,
            destinationLabel = destinationLabel,
            settings = settings,
            segmentsFlow = viewModel.observeSegments(detail.id),
            onRename = { viewModel.renameDownloadIfEditable(detail.id, it) },
            onChangeUrl = { viewModel.updateDownloadSourceUrlIfEditable(detail.id, it) },
            onRefreshUrl = {
                onDismiss()
                viewModel.requestOpenInBrowser(detail.url, refreshDownloadId = detail.id)
                onNavigateToBrowser()
            },
            onChangeConnections = { viewModel.updateDownloadConnectionsIfEditable(detail.id, it) },
            onChangeSpeedLimitKbps = { viewModel.updateDownloadSpeedLimitIfEditable(detail.id, it) },
            onVerify = { viewModel.verifyFileSha256(detail) },
            onDismiss = onDismiss
        )
    } else {
        LaunchedEffect(targetId) { onDismiss() }
    }
}
@Composable
private fun HomeTotalSpeedValue(
    viewModel: TylosViewModel,
    locale: Locale
) {
    val liveSpeeds by viewModel.liveSpeeds.collectAsState()
    val totalLiveBps = remember(liveSpeeds) { liveSpeeds.values.sum() }
    Text(
        text = SpeedFormat.format(totalLiveBps, locale),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.ExtraBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun LiveQueueActiveSummaryText(
    activeCount: Int,
    viewModel: TylosViewModel,
    locale: Locale
) {
    val nf = remember(locale) { LocaleNumbers.integer(locale) }
    val liveSpeeds by viewModel.liveSpeeds.collectAsState()
    val totalLiveBps = remember(liveSpeeds) { liveSpeeds.values.sum() }
    Text(
        text = stringResource(
            R.string.downloads_queue_bar_active,
            nf.format(activeCount.toLong()),
            SpeedFormat.format(totalLiveBps, locale)
        ),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun HomeLiveDownloadCard(
    item: DownloadEntity,
    torrentTask: TorrentTaskEntity?,
    viewModel: TylosViewModel,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onRevalidate: () -> Unit,
    onRestart: () -> Unit,
    onCancel: () -> Unit,
    onSchedule: () -> Unit,
    onUnschedule: () -> Unit,
    onDelete: () -> Unit,
    onVerify: () -> Unit,
    onRefreshInBrowser: () -> Unit,
    onPreviewArchive: () -> Unit,
    onEditTorrent: () -> Unit,
    onStopSeedingNow: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    isSelected: Boolean = false,
    selectionMode: Boolean = false,
    onToggleSelect: () -> Unit = {},
    onLongPressSelect: () -> Unit,
    onOpenDetails: () -> Unit
) {
    val isLiveItem = item.status == DownloadStatus.ACTIVE ||
            item.status == DownloadStatus.VERIFYING ||
            item.status == DownloadStatus.PUBLISHING

    val speedBps = if (isLiveItem) {
        val state by remember(item.id, viewModel) {
            viewModel.liveSpeeds.map { it[item.id] ?: 0L }.distinctUntilChanged()
        }.collectAsState(initial = 0L)
        state
    } else {
        0L
    }

    val liveDownloadedBytes = if (isLiveItem) {
        val state by remember(item.id, viewModel) {
            viewModel.liveBytes.map { it[item.id] }.distinctUntilChanged()
        }.collectAsState(initial = null)
        state
    } else {
        null
    }

    val publishFraction = if (item.status == DownloadStatus.PUBLISHING) {
        val state by remember(item.id, viewModel) {
            viewModel.publishingProgress.map { it[item.id] }.distinctUntilChanged()
        }.collectAsState(initial = null)
        state
    } else {
        null
    }

    val torrentLive = if (isLiveItem && torrentTask != null) {
        val state by remember(item.id, viewModel) {
            viewModel.torrentLiveStates.map { it[item.id] }.distinctUntilChanged()
        }.collectAsState(initial = null)
        state
    } else {
        null
    }
    DownloadItemCard(
        item = item,
        speedBps = speedBps,
        liveDownloadedBytes = liveDownloadedBytes,
        publishFraction = publishFraction,
        onPause = onPause,
        onResume = onResume,
        onRetry = onRetry,
        onRevalidate = onRevalidate,
        onRestart = onRestart,
        onCancel = onCancel,
        onSchedule = onSchedule,
        onUnschedule = onUnschedule,
        onDelete = onDelete,
        onVerify = onVerify,
        onRefreshInBrowser = onRefreshInBrowser,
        onPreviewArchive = onPreviewArchive,
        torrentTask = torrentTask,
        torrentLive = torrentLive,
        onEditTorrent = onEditTorrent,
        onStopSeedingNow = onStopSeedingNow,
        onOpen = onOpen,
        onShare = onShare,
        isSelected = isSelected,
        selectionMode = selectionMode,
        onToggleSelect = onToggleSelect,
        onLongPressSelect = onLongPressSelect,
        onOpenDetails = onOpenDetails
    )
}
@Composable
fun HomeScreen(
    viewModel: TylosViewModel,
    onOpenAddDialog: (String) -> Unit,
    onNavigateToDownloads: () -> Unit,
    onNavigateToBrowser: () -> Unit,
    onPreviewArchive: (DownloadEntity) -> Unit = {},
    onPickTorrentFile: (Uri) -> Unit = {},
    onEditTorrent: (Long) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val locale = ContextLocale.of(context)
    val active by viewModel.activeDownloads.collectAsState()
    val recovery by viewModel.recoveryDownloads.collectAsState()
    val all by viewModel.allDownloads.collectAsState()
    val recentDownloads = remember(all) { all.take(6) }
    val torrentTasks by viewModel.torrentTasks.collectAsState()
    val totalBytes by viewModel.totalCompletedBytes.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val clipboardEmptyMsg = stringResource(R.string.browser_clipboard_empty)
    val fileNotAccessibleMsg = stringResource(R.string.files_not_accessible)

    var quickUrl by rememberSaveable { mutableStateOf("") }
    var showBulkDialog by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<DeleteDialogRequest?>(null) }
    var pendingScheduleIds by remember { mutableStateOf<List<Long>?>(null) }
    var detailsTargetId by rememberSaveable { mutableStateOf<Long?>(null) }

    val primaryColor = MaterialTheme.colorScheme.primary
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 14.dp, bottom = 24.dp)
    ) {
        // Brand Header with Tactile Compact Action Pills
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tylos_mark),
                        contentDescription = null,
                        tint = primaryColor,
                        modifier = Modifier.size(34.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (active.isNotEmpty()) {
                                pluralStringResource(
                                    R.plurals.home_active_streams,
                                    active.size,
                                    LocaleNumbers.integer(locale).format(active.size.toLong())
                                )
                            } else {
                                stringResource(R.string.home_subtitle_engine)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active.isNotEmpty()) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Surface(
                        onClick = { showBulkDialog = true },
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp,
                        shadowElevation = 2.dp,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    ) {
                        Row(
                            modifier = Modifier
                                .height(36.dp)
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.List,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = stringResource(R.string.action_bulk_add),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }

                    Surface(
                        onClick = { onOpenAddDialog("") },
                        shape = RoundedCornerShape(12.dp),
                        color = primaryColor,
                        shadowElevation = 3.dp,
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f))
                    ) {
                        Row(
                            modifier = Modifier
                                .height(36.dp)
                                .padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.action_add),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimary,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // Modernized Quick URL Capture Card with Direct Clipboard Paste
        item {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                shadowElevation = 2.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.home_quick_capture),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )

                        Surface(
                            onClick = {
                                val pasted = viewModel.readClipboardUrlOnUserTap()
                                if (!pasted.isNullOrBlank()) {
                                    quickUrl = pasted
                                } else {
                                    viewModel.showBanner(clipboardEmptyMsg)
                                }
                            },
                            shape = RoundedCornerShape(11.dp),
                            color = primaryColor.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.28f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                ClipboardPasteGlyph(color = primaryColor, size = 14.dp)
                                Text(
                                    text = stringResource(R.string.home_paste_clipboard),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = primaryColor
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Surface(
                                shape = RoundedCornerShape(15.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
                                border = BorderStroke(
                                    1.dp,
                                    if (quickUrl.isNotBlank()) primaryColor.copy(alpha = 0.55f)
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier.weight(1f),
                                        contentAlignment = Alignment.CenterStart
                                    ) {
                                        if (quickUrl.isEmpty()) {
                                            Text(
                                                text = stringResource(R.string.hint_enter_url),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        BasicTextField(
                                            value = quickUrl,
                                            onValueChange = { quickUrl = it },
                                            singleLine = true,
                                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                                color = MaterialTheme.colorScheme.onSurface
                                            ),
                                            cursorBrush = SolidColor(primaryColor),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                    if (quickUrl.isNotEmpty()) {
                                        IconButton(
                                            onClick = { quickUrl = "" },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Close,
                                                contentDescription = stringResource(R.string.action_clear),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Button(
                            onClick = {
                                if (quickUrl.isNotBlank()) {
                                    onOpenAddDialog(quickUrl.trim())
                                    quickUrl = ""
                                }
                            },
                            enabled = quickUrl.isNotBlank(),
                            shape = RoundedCornerShape(15.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            elevation = ButtonDefaults.buttonElevation(
                                defaultElevation = 2.dp,
                                pressedElevation = 0.dp
                            ),
                            modifier = Modifier.height(46.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.action_start),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // Live Telemetry Row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                UdmCard(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (active.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(primaryColor)
                            )
                        }
                        Text(
                            text = stringResource(R.string.home_active_downloads),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = LocaleNumbers.integer(locale).format(active.size.toLong()),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = primaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                UdmCard(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.home_total_speed),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    HomeTotalSpeedValue(
                        viewModel = viewModel,
                        locale = locale
                    )
                }
                UdmCard(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.home_total_saved),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = ByteFormat.format(totalBytes, locale),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Recovery Center Banner for failed/interrupted links
        if (recovery.isNotEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(22.dp)
                            )
                            Column {
                                Text(
                                    text = stringResource(R.string.recovery_center_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    text = stringResource(R.string.recovery_center_desc, recovery.size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        FilledTonalButton(
                            onClick = {
                                viewModel.selectDownloadsTab(DownloadsTab.RECOVERY)
                                onNavigateToDownloads()
                            },
                            modifier = Modifier.heightIn(min = 40.dp)
                        ) {
                            Text(stringResource(R.string.action_review))
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.home_section_recent),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (all.isNotEmpty()) {
                    TextButton(onClick = onNavigateToDownloads) {
                        Text(stringResource(R.string.action_view_all))
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        if (all.isEmpty()) {
            item {
                UdmEmptyState(
                    title = stringResource(R.string.home_title),
                    description = stringResource(R.string.home_no_downloads)
                )
            }
        } else {
            items(recentDownloads, key = { it.id }) { item ->
                HomeLiveDownloadCard(
                    item = item,
                    torrentTask = torrentTasks[item.id],
                    viewModel = viewModel,
                    onPause = { viewModel.pause(item.id) },
                    onResume = { viewModel.resume(item.id) },
                    onRetry = { viewModel.retry(item.id) },
                    onRevalidate = { viewModel.revalidate(item.id) },
                    onRestart = { viewModel.restart(item.id) },
                    onCancel = { viewModel.cancel(item.id) },
                    onSchedule = {
                        if (settings.smartScheduleEnabled) {
                            viewModel.scheduleDownloads(listOf(item.id))
                        } else {
                            pendingScheduleIds = listOf(item.id)
                        }
                    },
                    onUnschedule = { viewModel.unscheduleDownloads(listOf(item.id)) },
                    onDelete = { pendingDelete = DeleteDialogRequest(listOf(item), isClearAll = false) },
                    onVerify = { viewModel.verifyFileSha256(item) },
                    onRefreshInBrowser = {
                        viewModel.requestOpenInBrowser(item.url, refreshDownloadId = item.id)
                        onNavigateToBrowser()
                    },
                    onPreviewArchive = { onPreviewArchive(item) },
                    onEditTorrent = { onEditTorrent(item.id) },
                    onStopSeedingNow = { viewModel.finishTorrentSeeding(item.id) },
                    onOpen = { viewModel.openOrInstallDownload(item, onOpenTorrentUri = onPickTorrentFile) },
                    onShare = {
                        scope.launch {
                            val shareIntent = viewModel.buildShareFileIntent(item)
                            if (shareIntent != null) {
                                runCatching {
                                    context.startActivity(Intent.createChooser(shareIntent, item.fileName))
                                }.onFailure {
                                    viewModel.showBanner(fileNotAccessibleMsg)
                                }
                            } else {
                                viewModel.showBanner(fileNotAccessibleMsg)
                            }
                        }
                    },
                    onLongPressSelect = { detailsTargetId = item.id },
                    onOpenDetails = { detailsTargetId = item.id }
                )
            }
        }
    }

    if (showBulkDialog) {
        BulkAddDialog(
            initialText = "",
            viewModel = viewModel,
            onDismiss = { showBulkDialog = false }
        )
    }

    pendingDelete?.let { req ->
        DeleteDownloadsConfirmDialog(
            items = req.items,
            isClearAll = req.isClearAll,
            onDismiss = { pendingDelete = null },
            onConfirm = { deleteFiles ->
                viewModel.deleteDownloads(req.items, deleteFilesFromDevice = deleteFiles)
                pendingDelete = null
            }
        )
    }

    pendingScheduleIds?.let { ids ->
        QuickSmartScheduleSheet(
            settings = settings,
            canScheduleExactAlarms = viewModel.canScheduleExactAlarms(),
            pendingDownloadIds = ids,
            onSave = { enabled, sh, sm, eh, em, stopAfter ->
                viewModel.saveQuickSmartSchedule(
                    enabled = enabled,
                    startHour = sh,
                    startMinute = sm,
                    endHour = eh,
                    endMinute = em,
                    stopAfterQueue = stopAfter,
                    downloadIdsToSchedule = ids
                )
                pendingScheduleIds = null
            },
            onDismiss = { pendingScheduleIds = null }
        )
    }
    LiveDownloadDetailsHost(
        targetId = detailsTargetId,
        allDownloads = all,
        settings = settings,
        viewModel = viewModel,
        onNavigateToBrowser = onNavigateToBrowser,
        onDismiss = { detailsTargetId = null }
    )
}

@Composable
private fun EnqueueModeSelector(
    selectedMode: EnqueueMode,
    smartScheduleEnabled: Boolean,
    scheduleWindowLabel: String?,
    onSelect: (EnqueueMode) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.enqueue_mode_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = selectedMode == EnqueueMode.START_NOW,
                onClick = { onSelect(EnqueueMode.START_NOW) },
                shape = RoundedCornerShape(12.dp),
                label = { Text(stringResource(R.string.enqueue_mode_start_now)) }
            )
            FilterChip(
                selected = selectedMode == EnqueueMode.ADD_PAUSED,
                onClick = { onSelect(EnqueueMode.ADD_PAUSED) },
                shape = RoundedCornerShape(12.dp),
                label = { Text(stringResource(R.string.enqueue_mode_add_paused)) }
            )
            if (smartScheduleEnabled) {
                val label = if (!scheduleWindowLabel.isNullOrBlank()) {
                    "${stringResource(R.string.enqueue_mode_schedule)} ($scheduleWindowLabel)"
                } else {
                    stringResource(R.string.enqueue_mode_schedule)
                }
                FilterChip(
                    selected = selectedMode == EnqueueMode.SCHEDULE_QUEUE,
                    onClick = { onSelect(EnqueueMode.SCHEDULE_QUEUE) },
                    shape = RoundedCornerShape(12.dp),
                    label = { Text(label) }
                )
            }
        }
    }
}

private fun formatScheduleClock(hour: Int, minute: Int, locale: Locale): String =
    BidiText.ltr(
        "${LocaleNumbers.padded(locale, hour, 2)}:${LocaleNumbers.padded(locale, minute, 2)}"
    )

@Composable
fun BulkAddDialog(
    initialText: String,
    viewModel: TylosViewModel,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val settings by viewModel.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var bulkText by rememberSaveable { mutableStateOf(initialText) }
    var allowHttp by rememberSaveable { mutableStateOf(settings.allowInsecureHttp) }
    var wildcardFrom by rememberSaveable { mutableStateOf("1") }
    var wildcardTo by rememberSaveable { mutableStateOf("10") }
    var wildcardPadding by rememberSaveable { mutableStateOf("0") }
    var enqueueModeManuallySelected by rememberSaveable { mutableStateOf(false) }

    val outsideScheduleNow = remember(
        settings.smartScheduleEnabled,
        settings.smartScheduleStartHour,
        settings.smartScheduleStartMinute,
        settings.smartScheduleEndHour,
        settings.smartScheduleEndMinute
    ) {
        settings.smartScheduleEnabled && !viewModel.isWithinSmartScheduleNow(settings)
    }

    var enqueueMode by rememberSaveable {
        mutableStateOf(
            when {
                outsideScheduleNow -> EnqueueMode.SCHEDULE_QUEUE
                initialText.lineSequence().count { it.isNotBlank() } >= 5 -> EnqueueMode.ADD_PAUSED
                else -> EnqueueMode.START_NOW
            }
        )
    }

    val wildcardRange = remember(wildcardFrom, wildcardTo, wildcardPadding) {
        val from = wildcardFrom.toLongOrNull()
        val to = wildcardTo.toLongOrNull()
        val padding = wildcardPadding.toIntOrNull()?.coerceIn(0, 18) ?: 0
        if (from != null && to != null) BatchUrlExpander.WildcardRange(from, to, padding) else null
    }
    var expandedInput by remember { mutableStateOf("") }
    var expansionRejected by remember { mutableIntStateOf(0) }
    var expansionInputTooLong by remember { mutableStateOf(false) }
    var bulkComputing by remember { mutableStateOf(true) }
    var parsed by remember { mutableStateOf(BatchParser.parse("")) }

    LaunchedEffect(bulkText, wildcardRange, outsideScheduleNow) {
        bulkComputing = true
        delay(150)
        val computed = withContext(Dispatchers.Default) {
            val expanded = BatchUrlExpander.expand(bulkText, wildcardRange)
            expanded to BatchParser.parse(expanded.text)
        }
        expandedInput = computed.first.text
        expansionRejected = computed.first.rejectedPatterns
        expansionInputTooLong = computed.first.inputRejected
        parsed = computed.second
        bulkComputing = false
        if (!enqueueModeManuallySelected) {
            enqueueMode = when {
                outsideScheduleNow -> EnqueueMode.SCHEDULE_QUEUE
                computed.second.accepted.size >= 5 -> EnqueueMode.ADD_PAUSED
                else -> EnqueueMode.START_NOW
            }
        }
    }

    val scheduleWindowLabel = if (settings.smartScheduleEnabled) {
        "${formatScheduleClock(settings.smartScheduleStartHour, settings.smartScheduleStartMinute, locale)}–${
            formatScheduleClock(settings.smartScheduleEndHour, settings.smartScheduleEndMinute, locale)
        }"
    } else null

    val pickTxt = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                            val out = StringBuilder()
                            val chunk = CharArray(8192)
                            while (out.length <= BatchUrlExpander.MAX_INPUT_CHARS) {
                                val n = reader.read(chunk)
                                if (n < 0) break
                                out.append(chunk, 0, n)
                            }
                            out.toString().take(BatchUrlExpander.MAX_INPUT_CHARS + 1)
                        }.orEmpty()
                    }.getOrDefault("")
                }
                if (imported.isNotBlank()) {
                    bulkText = listOf(bulkText.trimEnd(), imported.trim())
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(stringResource(R.string.action_bulk_add)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        value = bulkText,
                        onValueChange = { bulkText = it },
                        placeholder = { Text(stringResource(R.string.hint_bulk_urls)) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp)
                    )
                }

                if ('*' in bulkText) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = wildcardFrom,
                            onValueChange = { wildcardFrom = it.filter { ch -> ch.isDigit() || ch == '-' } },
                            label = { Text(stringResource(R.string.bulk_range_from)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = wildcardTo,
                            onValueChange = { wildcardTo = it.filter { ch -> ch.isDigit() || ch == '-' } },
                            label = { Text(stringResource(R.string.bulk_range_to)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = wildcardPadding,
                            onValueChange = { wildcardPadding = it.filter(Char::isDigit).take(2) },
                            label = { Text(stringResource(R.string.bulk_range_padding)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(0.8f)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { pickTxt.launch(arrayOf("text/plain")) },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_import_txt))
                    }
                }

                EnqueueModeSelector(
                    selectedMode = enqueueMode,
                    smartScheduleEnabled = settings.smartScheduleEnabled,
                    scheduleWindowLabel = scheduleWindowLabel,
                    onSelect = {
                        enqueueModeManuallySelected = true
                        enqueueMode = it
                    }
                )

                if (parsed.hasInsecure) {
                    FilterChip(
                        selected = allowHttp,
                        onClick = { allowHttp = !allowHttp },
                        label = { Text(stringResource(R.string.add_allow_http_batch)) }
                    )
                }

                if (!parsed.isEmpty || expansionRejected > 0 || expansionInputTooLong) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.bulk_parse_summary, parsed.accepted.size, parsed.rejected.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (expansionRejected > 0) {
                            Text(
                                text = stringResource(R.string.bulk_expansion_rejected, expansionRejected),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (expansionInputTooLong) {
                            Text(
                                text = stringResource(R.string.bulk_input_too_long, BatchUrlExpander.MAX_INPUT_CHARS),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            val actionLabel = when (enqueueMode) {
                EnqueueMode.START_NOW -> stringResource(R.string.action_start)
                EnqueueMode.ADD_PAUSED -> stringResource(R.string.enqueue_action_add_paused)
                EnqueueMode.SCHEDULE_QUEUE -> stringResource(R.string.enqueue_action_schedule)
            }
            val countLabel = LocaleNumbers.integer(locale).format(parsed.accepted.size.toLong())
            Button(
                enabled = parsed.accepted.isNotEmpty() && !bulkComputing,
                onClick = {
                    viewModel.importBulkUrls(
                        rawText = expandedInput,
                        allowInsecureHttp = allowHttp,
                        enqueueMode = enqueueMode
                    )
                    onDismiss()
                }
            ) {
                Text("$actionLabel ($countLabel)")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

private fun downloadsTabLabelRes(tab: DownloadsTab): Int = when (tab) {
    DownloadsTab.ALL -> R.string.downloads_tab_all
    DownloadsTab.ACTIVE -> R.string.downloads_tab_active
    DownloadsTab.QUEUED -> R.string.downloads_tab_queued
    DownloadsTab.PAUSED -> R.string.downloads_tab_paused
    DownloadsTab.COMPLETED -> R.string.downloads_tab_completed
    DownloadsTab.FAILED -> R.string.downloads_tab_failed
    DownloadsTab.RECOVERY -> R.string.downloads_tab_recovery
}

@Composable
fun DownloadsScreen(
    viewModel: TylosViewModel,
    onOpenAddDialog: (String) -> Unit,
    onNavigateToBrowser: () -> Unit,
    onPreviewArchive: (DownloadEntity) -> Unit = {},
    onPickTorrentFile: (Uri) -> Unit = {},
    onEditTorrent: (Long) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val locale = ContextLocale.of(context)
    val fileNotAccessibleMsg = stringResource(R.string.files_not_accessible)
    val settings by viewModel.settings.collectAsState()
    val selectedTab by viewModel.selectedDownloadsTab.collectAsState()
    val selectedCategory by viewModel.selectedCategoryGroup.collectAsState()
    val categoryGroups by viewModel.distinctCategoryGroups.collectAsState()
    val searchQuery by viewModel.downloadsSearchQuery.collectAsState()
    val sortOrder by viewModel.downloadsSortOrder.collectAsState()
    val torrentsOnly by viewModel.downloadsTorrentsOnly.collectAsState()

    val all by viewModel.allDownloads.collectAsState()
    val displayed by viewModel.displayedDownloads.collectAsState()
    val queueStats by viewModel.downloadsQueueStats.collectAsState()
    val active by viewModel.activeDownloads.collectAsState()
    val queued by viewModel.queuedDownloads.collectAsState()
    val paused by viewModel.pausedDownloads.collectAsState()
    val completed by viewModel.completedDownloads.collectAsState()
    val failed by viewModel.failedDownloads.collectAsState()
    val recovery by viewModel.recoveryDownloads.collectAsState()
    val torrentTasks by viewModel.torrentTasks.collectAsState()

    var showFilterSheet by rememberSaveable { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showBulkDialog by rememberSaveable { mutableStateOf(false) }

    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var lastSelectionAnchorId by remember { mutableStateOf<Long?>(null) }
    var pendingDelete by remember { mutableStateOf<DeleteDialogRequest?>(null) }
    var pendingScheduleIds by remember { mutableStateOf<List<Long>?>(null) }
    var detailsTargetId by rememberSaveable { mutableStateOf<Long?>(null) }
    val listState = rememberLazyListState()
    var lastReorderMoveUp by remember { mutableStateOf<Boolean?>(null) }
    var lastReorderAtMs by remember { mutableLongStateOf(0L) }

    val torrentFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onPickTorrentFile(uri)
    }

    val tabCounts = remember(all.size, active.size, queued.size, paused.size, completed.size, failed.size, recovery.size) {
        mapOf(
            DownloadsTab.ALL to all.size,
            DownloadsTab.ACTIVE to active.size,
            DownloadsTab.QUEUED to queued.size,
            DownloadsTab.PAUSED to paused.size,
            DownloadsTab.COMPLETED to completed.size,
            DownloadsTab.FAILED to failed.size,
            DownloadsTab.RECOVERY to recovery.size
        )
    }

    val activeFilterCount = remember(selectedTab, selectedCategory, torrentsOnly, torrentTasks, sortOrder) {
        var count = 0
        if (selectedTab != DownloadsTab.ALL) count++
        if (selectedTab != DownloadsTab.RECOVERY) {
            if (selectedCategory != CategoryIndex.Group.ALL) count++
            if (torrentsOnly && torrentTasks.isNotEmpty()) count++
        }
        if (sortOrder != DownloadsSortOrder.NEWEST) count++
        count
    }

    LaunchedEffect(selectedTab, selectedCategory, torrentsOnly) {
        if (selectedIds.isNotEmpty()) {
            selectedIds = emptySet()
            lastSelectionAnchorId = null
        }
    }
    LaunchedEffect(displayed) {
        if (selectedIds.isNotEmpty()) {
            val validIds = displayed.mapTo(HashSet()) { it.id }
            val pruned = selectedIds.intersect(validIds)
            if (pruned.size != selectedIds.size) {
                selectedIds = pruned
                if (lastSelectionAnchorId !in pruned) {
                    lastSelectionAnchorId = pruned.lastOrNull()
                }
            }
        }
    }

    val selectionMode = selectedIds.isNotEmpty()
    val displayedIds = remember(displayed) { displayed.map { it.id } }
    LaunchedEffect(displayedIds) {
        val moveUp = lastReorderMoveUp ?: return@LaunchedEffect
        if (!selectionMode || System.currentTimeMillis() - lastReorderAtMs > 1_500L) {
            lastReorderMoveUp = null
            return@LaunchedEffect
        }
        val targetEntityIdx = if (moveUp) {
            displayed.indexOfFirst { it.id in selectedIds }
        } else {
            displayed.indexOfLast { it.id in selectedIds }
        }
        if (targetEntityIdx >= 0) {
            val layoutInfo = listState.layoutInfo
            val visibleItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetEntityIdx }
            val isComfortablyVisible = visibleItem != null &&
                    visibleItem.offset >= layoutInfo.viewportStartOffset + 8 &&
                    (visibleItem.offset + visibleItem.size) <= layoutInfo.viewportEndOffset - 8
            if (!isComfortablyVisible) {
                val scrollTo = if (moveUp) {
                    (targetEntityIdx - 1).coerceAtLeast(0)
                } else {
                    val visibleCount = layoutInfo.visibleItemsInfo.size.coerceAtLeast(2)
                    (targetEntityIdx - (visibleCount - 2).coerceAtLeast(1)).coerceAtLeast(0)
                }
                listState.animateScrollToItem(scrollTo)
            }
        }
    }

    val selectedEntities = remember(displayed, selectedIds) {
        if (selectedIds.isEmpty()) emptyList() else displayed.filter { it.id in selectedIds }
    }
    val hasPausableSelected = remember(selectedEntities) {
        selectedEntities.any { it.status == DownloadStatus.ACTIVE || it.status == DownloadStatus.QUEUED }
    }
    val hasResumableSelected = remember(selectedEntities) {
        selectedEntities.any { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }
    }
    val schedulableSelectedIds = remember(selectedEntities) {
        selectedEntities
            .filter {
                (it.status == DownloadStatus.ACTIVE ||
                        it.status == DownloadStatus.QUEUED ||
                        it.status == DownloadStatus.PAUSED ||
                        it.status == DownloadStatus.FAILED) &&
                        !(it.status == DownloadStatus.PAUSED && it.pauseReason == PauseReason.SCHEDULE_WINDOW)
            }
            .map { it.id }
    }
    val reorderableSelectedIds = remember(selectedEntities) {
        selectedEntities
            .filter {
                it.status == DownloadStatus.QUEUED ||
                        it.status == DownloadStatus.PAUSED ||
                        it.status == DownloadStatus.FAILED
            }
            .mapTo(LinkedHashSet()) { it.id }
    }
    val hasMultipleQueueable = remember(displayed) {
        displayed.count {
            it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.PAUSED ||
                    it.status == DownloadStatus.FAILED
        } >= 2
    }

    val allDisplayedSelected = displayed.isNotEmpty() && selectedIds.size == displayed.size


    val selectedIndices = remember(displayed, selectedIds) {
        if (selectedIds.size < 2) emptyList()
        else displayed.mapIndexedNotNull { idx, entity -> if (entity.id in selectedIds) idx else null }
    }
    val hasRangeGap = remember(selectedIndices) {
        selectedIndices.size >= 2 && (selectedIndices.last() - selectedIndices.first() + 1) > selectedIndices.size
    }

    fun selectRangeBetween(anchorId: Long, targetId: Long) {
        val aIdx = displayed.indexOfFirst { it.id == anchorId }
        val bIdx = displayed.indexOfFirst { it.id == targetId }
        if (aIdx >= 0 && bIdx >= 0) {
            val from = minOf(aIdx, bIdx)
            val to = maxOf(aIdx, bIdx)
            val rangeIds = displayed.subList(from, to + 1).map { it.id }
            selectedIds = selectedIds + rangeIds
            lastSelectionAnchorId = targetId
        }
    }
    val showLiveQueueBar = !selectionMode && (queueStats.activeOrQueuedCount > 0 || queueStats.pausedCount > 0)
    Column(modifier = Modifier.fillMaxSize()) {
        if (selectionMode) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        IconButton(
                            onClick = {
                                selectedIds = emptySet()
                                lastSelectionAnchorId = null
                                lastReorderMoveUp = null
                            },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.common_close),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Text(
                            text = stringResource(
                                R.string.downloads_selected_count,
                                LocaleNumbers.integer(locale).format(selectedIds.size.toLong())
                            ),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (hasRangeGap) {
                            FilledTonalIconButton(
                                onClick = {
                                    val firstIdx = selectedIndices.first()
                                    val lastIdx = selectedIndices.last()
                                    selectedIds = selectedIds + displayed.subList(firstIdx, lastIdx + 1).map { it.id }
                                    lastSelectionAnchorId = displayed[lastIdx].id
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                RangeSelectGlyph(
                                    color = MaterialTheme.colorScheme.primary,
                                    size = 17.dp
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                if (allDisplayedSelected) {
                                    selectedIds = emptySet()
                                    lastSelectionAnchorId = null
                                    lastReorderMoveUp = null
                                } else {
                                    selectedIds = displayed.mapTo(LinkedHashSet()) { it.id }
                                    lastSelectionAnchorId = displayed.lastOrNull()?.id
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    if (allDisplayedSelected) R.string.torrent_select_none else R.string.action_select_all
                                ),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
        } else {
            // Minimalist Header: Title + Count + .torrent + Add + Clean Overflow Menu
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = stringResource(R.string.downloads_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (all.isNotEmpty()) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = LocaleNumbers.integer(locale).format(all.size.toLong()),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            torrentFilePicker.launch(
                                arrayOf("application/x-bittorrent", "application/octet-stream", "*/*")
                            )
                        },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier.height(36.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.torrent_pick_file),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    FilledTonalIconButton(
                        onClick = { onOpenAddDialog("") },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = stringResource(R.string.action_add),
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    Box {
                        IconButton(
                            onClick = { showOverflowMenu = true },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.action_more_options),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_bulk_add)) },
                                leadingIcon = {
                                    Icon(Icons.AutoMirrored.Filled.List, contentDescription = null, modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    showBulkDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.settings_smart_schedule_title)) },
                                leadingIcon = {
                                    ScheduleClockGlyph(
                                        color = if (settings.smartScheduleEnabled) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface,
                                        size = 17.dp
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    pendingScheduleIds = emptyList()
                                }
                            )
                            if (displayed.isNotEmpty() && selectedTab != DownloadsTab.RECOVERY) {
                                DropdownMenuItem(
                                    text = {
                                        val countStr = LocaleNumbers.integer(locale).format(displayed.size.toLong())
                                        Text("${stringResource(R.string.action_select_all)} ($countStr)")
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        selectedIds = displayed.mapTo(LinkedHashSet()) { it.id }
                                        lastSelectionAnchorId = displayed.lastOrNull()?.id
                                    }
                                )
                            }
                            if (queueStats.activeOrQueuedCount > 0) {
                                DropdownMenuItem(
                                    text = {
                                        val countStr = LocaleNumbers.integer(locale).format(queueStats.activeOrQueuedCount.toLong())
                                        Text("${stringResource(R.string.action_pause_all)} ($countStr)")
                                    },
                                    leadingIcon = {
                                        PauseGlyph(color = MaterialTheme.colorScheme.onSurface, size = 16.dp)
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        viewModel.pauseAllDownloads()
                                    }
                                )
                            }
                            if (queueStats.pausedCount > 0) {
                                DropdownMenuItem(
                                    text = {
                                        val resumeCount = if (queueStats.userPausedCount > 0) {
                                            queueStats.userPausedCount
                                        } else {
                                            queueStats.pausedCount
                                        }
                                        val countStr = LocaleNumbers.integer(locale).format(resumeCount.toLong())
                                        Text("${stringResource(R.string.action_resume_all)} ($countStr)")
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        viewModel.resumeAllPausedDownloads()
                                    }
                                )
                            }
                            if (displayed.isNotEmpty()) {
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = {
                                        val countStr = LocaleNumbers.integer(locale).format(displayed.size.toLong())
                                        Text(
                                            text = "${stringResource(R.string.action_clear_list)} ($countStr)",
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        pendingDelete = DeleteDialogRequest(
                                            items = displayed,
                                            isClearAll = true
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Clean Search + Unified Filter Row
            if (all.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        border = BorderStroke(
                            1.dp,
                            if (searchQuery.isNotEmpty()) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Box(
                                modifier = Modifier.weight(1f),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.downloads_search_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = { viewModel.setDownloadsSearchQuery(it) },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            if (searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { viewModel.setDownloadsSearchQuery("") },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.action_clear),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                        }
                    }

                    val hasActiveFilters = activeFilterCount > 0
                    val filterLabel = when {
                        sortOrder == DownloadsSortOrder.QUEUE_ORDER && activeFilterCount == 1 ->
                            stringResource(R.string.downloads_sort_queue_order)
                        selectedTab != DownloadsTab.ALL && activeFilterCount == 1 ->
                            stringResource(downloadsTabLabelRes(selectedTab))
                        torrentsOnly && torrentTasks.isNotEmpty() && activeFilterCount == 1 ->
                            stringResource(R.string.torrent_filter_chip)
                        selectedCategory != CategoryIndex.Group.ALL && activeFilterCount == 1 ->
                            stringResource(categoryLabelRes(selectedCategory))
                        else -> stringResource(R.string.downloads_filter_chip)
                    }
                    Surface(
                        onClick = { showFilterSheet = true },
                        shape = RoundedCornerShape(14.dp),
                        color = if (hasActiveFilters) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (hasActiveFilters) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier.height(40.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            FilterSlidersGlyph(
                                color = if (hasActiveFilters) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                size = 15.dp
                            )
                            Text(
                                text = filterLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (hasActiveFilters) FontWeight.Bold else FontWeight.Medium,
                                color = if (hasActiveFilters) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1
                            )
                            if (activeFilterCount > 1) {
                                Box(
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = LocaleNumbers.integer(locale).format(activeFilterCount.toLong()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            } else {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = if (hasActiveFilters) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }

                // Dismissible active-filter chips
                val hasDismissibleChips = selectedTab != DownloadsTab.ALL ||
                        (selectedTab != DownloadsTab.RECOVERY && selectedCategory != CategoryIndex.Group.ALL) ||
                        (selectedTab != DownloadsTab.RECOVERY && torrentsOnly && torrentTasks.isNotEmpty())
                if (hasDismissibleChips) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (selectedTab != DownloadsTab.ALL) {
                            FilterChip(
                                selected = true,
                                onClick = { viewModel.selectDownloadsTab(DownloadsTab.ALL) },
                                shape = RoundedCornerShape(11.dp),
                                label = {
                                    Text(
                                        text = stringResource(downloadsTabLabelRes(selectedTab)),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                trailingIcon = {
                                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                                }
                            )
                        }
                        if (selectedTab != DownloadsTab.RECOVERY && selectedCategory != CategoryIndex.Group.ALL) {
                            FilterChip(
                                selected = true,
                                onClick = { viewModel.selectCategoryGroup(CategoryIndex.Group.ALL) },
                                shape = RoundedCornerShape(11.dp),
                                label = {
                                    Text(
                                        text = stringResource(categoryLabelRes(selectedCategory)),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                trailingIcon = {
                                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                                }
                            )
                        }
                        if (selectedTab != DownloadsTab.RECOVERY && torrentsOnly && torrentTasks.isNotEmpty()) {
                            FilterChip(
                                selected = true,
                                onClick = { viewModel.setDownloadsTorrentsOnly(false) },
                                shape = RoundedCornerShape(11.dp),
                                label = {
                                    Text(
                                        text = stringResource(R.string.torrent_filter_chip),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                trailingIcon = {
                                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                                }
                            )
                        }
                    }
                }
            }

            // Contextual Live Queue Bar
            AnimatedVisibility(
                visible = showLiveQueueBar,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                val nf = remember(locale) { LocaleNumbers.integer(locale) }
                val hasRunning = queueStats.activeOrQueuedCount > 0
                val isScheduledOnlyWaiting = !hasRunning &&
                        queueStats.scheduledWaitingCount > 0 &&
                        queueStats.userPausedCount == 0

                val accentColor = when {
                    hasRunning -> MaterialTheme.colorScheme.primary
                    isScheduledOnlyWaiting -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.secondary
                }
                val staticSummaryText = when {
                    queueStats.activeCount > 0 -> null
                    queueStats.queuedCount > 0 -> stringResource(
                        R.string.downloads_queue_bar_queued,
                        nf.format(queueStats.queuedCount.toLong())
                    )
                    isScheduledOnlyWaiting -> stringResource(
                        R.string.downloads_queue_bar_scheduled,
                        nf.format(queueStats.scheduledWaitingCount.toLong()),
                        formatScheduleClock(settings.smartScheduleStartHour, settings.smartScheduleStartMinute, locale),
                        formatScheduleClock(settings.smartScheduleEndHour, settings.smartScheduleEndMinute, locale)
                    )
                    else -> stringResource(
                        R.string.downloads_queue_bar_paused,
                        nf.format(queueStats.userPausedCount.toLong())
                    )
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = accentColor.copy(alpha = 0.10f),
                    border = BorderStroke(1.dp, accentColor.copy(alpha = 0.30f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .then(
                                    if (isScheduledOnlyWaiting) {
                                        Modifier.clickable { pendingScheduleIds = emptyList() }
                                    } else {
                                        Modifier
                                    }
                                )
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(accentColor)
                            )
                            if (staticSummaryText != null) {
                                Text(
                                    text = staticSummaryText,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            } else {
                                LiveQueueActiveSummaryText(
                                    activeCount = queueStats.activeCount,
                                    viewModel = viewModel,
                                    locale = locale
                                )
                            }
                        }
                        if (hasRunning) {
                            FilledTonalButton(
                                onClick = { viewModel.pauseAllDownloads() },
                                shape = RoundedCornerShape(11.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                PauseGlyph(color = MaterialTheme.colorScheme.primary, size = 13.dp)
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = stringResource(R.string.action_pause_all),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        } else if (queueStats.userPausedCount > 0) {
                            FilledTonalButton(
                                onClick = { viewModel.resumeAllPausedDownloads() },
                                shape = RoundedCornerShape(11.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    text = stringResource(R.string.action_resume_all),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        } else if (isScheduledOnlyWaiting) {
                            FilledTonalButton(
                                onClick = { pendingScheduleIds = emptyList() },
                                shape = RoundedCornerShape(11.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                ScheduleClockGlyph(color = MaterialTheme.colorScheme.primary, size = 14.dp)
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = stringResource(R.string.browser_speed_dial_edit_mode),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }

        if (displayed.isEmpty()) {
            UdmEmptyState(
                title = if (selectedTab == DownloadsTab.RECOVERY) {
                    stringResource(R.string.downloads_tab_recovery)
                } else {
                    stringResource(R.string.downloads_title)
                },
                description = if (selectedTab == DownloadsTab.RECOVERY) {
                    stringResource(R.string.recovery_empty_description)
                } else {
                    stringResource(R.string.downloads_empty_description)
                },
                modifier = Modifier.weight(1f)
            )
        } else {
            val missingPartIndices = remember(displayed, sortOrder) {
                if (sortOrder == DownloadsSortOrder.NAME_ASC) {
                    MissingPartGapDetector.find(displayed.map { it.fileName })
                } else emptyList()
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(top = 4.dp, bottom = if (selectionMode) 8.dp else 24.dp)
            ) {
                if (missingPartIndices.isNotEmpty()) {
                    item(key = "missing_part_gap_hint") {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.34f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.28f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.downloads_missing_parts_hint,
                                    missingPartIndices.joinToString(", ") { LocaleNumbers.integer(locale).format(it.toLong()) }
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                            )
                        }
                    }
                }
                items(displayed, key = { it.id }) { item ->
                    if (selectedTab == DownloadsTab.RECOVERY) {
                        RecoveryItemCard(
                            item = item,
                            onResume = { viewModel.resume(item.id) },
                            onRevalidate = { viewModel.revalidate(item.id) },
                            onRestart = { viewModel.restart(item.id) },
                            onDiscard = { viewModel.cancel(item.id) },
                            onRefreshInBrowser = {
                                viewModel.requestOpenInBrowser(item.url, refreshDownloadId = item.id)
                                onNavigateToBrowser()
                            }
                        )
                    } else {
                        val isItemSelected = item.id in selectedIds
                        HomeLiveDownloadCard(
                            item = item,
                            torrentTask = torrentTasks[item.id],
                            viewModel = viewModel,
                            onPause = { viewModel.pause(item.id) },
                            onResume = { viewModel.resume(item.id) },
                            onRetry = { viewModel.retry(item.id) },
                            onRevalidate = { viewModel.revalidate(item.id) },
                            onRestart = { viewModel.restart(item.id) },
                            onCancel = { viewModel.cancel(item.id) },
                            onSchedule = {
                                if (settings.smartScheduleEnabled) {
                                    viewModel.scheduleDownloads(listOf(item.id))
                                } else {
                                    pendingScheduleIds = listOf(item.id)
                                }
                            },
                            onUnschedule = { viewModel.unscheduleDownloads(listOf(item.id)) },
                            onDelete = {
                                pendingDelete = DeleteDialogRequest(
                                    items = listOf(item),
                                    isClearAll = false
                                )
                            },
                            onVerify = { viewModel.verifyFileSha256(item) },
                            onRefreshInBrowser = {
                                viewModel.requestOpenInBrowser(item.url, refreshDownloadId = item.id)
                                onNavigateToBrowser()
                            },
                            onPreviewArchive = { onPreviewArchive(item) },
                            onEditTorrent = { onEditTorrent(item.id) },
                            onStopSeedingNow = { viewModel.finishTorrentSeeding(item.id) },
                            onOpen = {
                                viewModel.openOrInstallDownload(item, onOpenTorrentUri = onPickTorrentFile)
                            },
                            onShare = {
                                scope.launch {
                                    val shareIntent = viewModel.buildShareFileIntent(item)
                                    if (shareIntent != null) {
                                        runCatching {
                                            context.startActivity(Intent.createChooser(shareIntent, item.fileName))
                                        }.onFailure {
                                            viewModel.showBanner(fileNotAccessibleMsg)
                                        }
                                    } else {
                                        viewModel.showBanner(fileNotAccessibleMsg)
                                    }
                                }
                            },
                            isSelected = isItemSelected,
                            selectionMode = selectionMode,
                            onToggleSelect = {
                                if (isItemSelected) {
                                    val next = selectedIds - item.id
                                    selectedIds = next
                                    if (next.isEmpty()) {
                                        lastSelectionAnchorId = null
                                    } else if (lastSelectionAnchorId == item.id) {
                                        lastSelectionAnchorId = next.lastOrNull()
                                    }
                                } else {
                                    selectedIds = selectedIds + item.id
                                    lastSelectionAnchorId = item.id
                                }
                            },
                            onLongPressSelect = {
                                val anchor = lastSelectionAnchorId
                                if (selectionMode && anchor != null && anchor != item.id) {
                                    selectRangeBetween(anchor, item.id)
                                } else {
                                    selectedIds = selectedIds + item.id
                                    lastSelectionAnchorId = item.id
                                }
                            },
                            onOpenDetails = { detailsTargetId = item.id }
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = selectionMode,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp,
                shadowElevation = 4.dp,
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (reorderableSelectedIds.isNotEmpty() && hasMultipleQueueable) {
                            FilledTonalIconButton(
                                onClick = {
                                    lastReorderMoveUp = true
                                    lastReorderAtMs = System.currentTimeMillis()
                                    viewModel.moveDownloadsInQueue(reorderableSelectedIds, moveUp = true)
                                },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowUp,
                                    contentDescription = stringResource(R.string.action_move_up),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            FilledTonalIconButton(
                                onClick = {
                                    lastReorderMoveUp = false
                                    lastReorderAtMs = System.currentTimeMillis()
                                    viewModel.moveDownloadsInQueue(reorderableSelectedIds, moveUp = false)
                                },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = stringResource(R.string.action_move_down),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (hasResumableSelected) {
                            IconButton(
                                onClick = {
                                    val ids = selectedEntities
                                        .filter { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }
                                        .map { it.id }
                                    viewModel.resumeDownloads(ids)
                                    selectedIds = emptySet()
                                    lastSelectionAnchorId = null
                                    lastReorderMoveUp = null
                                },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = stringResource(R.string.common_resume),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                        }
                        if (hasPausableSelected) {
                            IconButton(
                                onClick = {
                                    val ids = selectedEntities
                                        .filter { it.status == DownloadStatus.ACTIVE || it.status == DownloadStatus.QUEUED }
                                        .map { it.id }
                                    viewModel.pauseDownloads(ids)
                                    selectedIds = emptySet()
                                    lastSelectionAnchorId = null
                                    lastReorderMoveUp = null
                                },
                                modifier = Modifier.size(36.dp)
                            ) {
                                PauseGlyph(
                                    color = MaterialTheme.colorScheme.primary,
                                    size = 18.dp
                                )
                            }
                        }
                        if (schedulableSelectedIds.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    if (settings.smartScheduleEnabled) {
                                        viewModel.scheduleDownloads(schedulableSelectedIds)
                                    } else {
                                        pendingScheduleIds = schedulableSelectedIds
                                    }
                                    selectedIds = emptySet()
                                    lastSelectionAnchorId = null
                                    lastReorderMoveUp = null
                                },
                                modifier = Modifier.size(36.dp)
                            ) {
                                ScheduleClockGlyph(
                                    color = MaterialTheme.colorScheme.primary,
                                    size = 19.dp
                                )
                            }
                        }
                        FilledTonalIconButton(
                            onClick = {
                                pendingDelete = DeleteDialogRequest(
                                    items = selectedEntities,
                                    isClearAll = false
                                )
                            },
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = stringResource(R.string.action_delete),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFilterSheet) {
        DownloadsFilterSortSheet(
            selectedTab = selectedTab,
            tabCounts = tabCounts,
            showCategories = selectedTab != DownloadsTab.RECOVERY,
            categoryGroups = categoryGroups,
            selectedCategory = selectedCategory,
            hasTorrents = torrentTasks.isNotEmpty(),
            torrentsOnly = torrentsOnly,
            sortOrder = sortOrder,
            onSelectTab = { viewModel.selectDownloadsTab(it) },
            onSelectCategory = { viewModel.selectCategoryGroup(it) },
            onToggleTorrentsOnly = { viewModel.setDownloadsTorrentsOnly(it) },
            onSelectSortOrder = { viewModel.setDownloadsSortOrder(it) },
            onReset = { viewModel.resetDownloadsFilters() },
            onDismiss = { showFilterSheet = false }
        )
    }

    if (showBulkDialog) {
        BulkAddDialog(
            initialText = "",
            viewModel = viewModel,
            onDismiss = { showBulkDialog = false }
        )
    }

    pendingDelete?.let { req ->
        DeleteDownloadsConfirmDialog(
            items = req.items,
            isClearAll = req.isClearAll,
            onDismiss = { pendingDelete = null },
            onConfirm = { deleteFiles ->
                viewModel.deleteDownloads(req.items, deleteFilesFromDevice = deleteFiles)
                selectedIds = emptySet()
                lastSelectionAnchorId = null
                pendingDelete = null
            }
        )
    }

    pendingScheduleIds?.let { ids ->
        QuickSmartScheduleSheet(
            settings = settings,
            canScheduleExactAlarms = viewModel.canScheduleExactAlarms(),
            pendingDownloadIds = ids,
            onSave = { enabled, sh, sm, eh, em, stopAfter ->
                viewModel.saveQuickSmartSchedule(
                    enabled = enabled,
                    startHour = sh,
                    startMinute = sm,
                    endHour = eh,
                    endMinute = em,
                    stopAfterQueue = stopAfter,
                    downloadIdsToSchedule = ids
                )
                pendingScheduleIds = null
            },
            onDismiss = { pendingScheduleIds = null }
        )
    }
    LiveDownloadDetailsHost(
        targetId = detailsTargetId,
        allDownloads = all,
        settings = settings,
        viewModel = viewModel,
        onNavigateToBrowser = onNavigateToBrowser,
        onDismiss = { detailsTargetId = null }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadsFilterSortSheet(
    selectedTab: DownloadsTab,
    tabCounts: Map<DownloadsTab, Int>,
    showCategories: Boolean,
    categoryGroups: List<CategoryIndex.Group>,
    selectedCategory: CategoryIndex.Group,
    hasTorrents: Boolean,
    torrentsOnly: Boolean,
    sortOrder: DownloadsSortOrder,
    onSelectTab: (DownloadsTab) -> Unit,
    onSelectCategory: (CategoryIndex.Group) -> Unit,
    onToggleTorrentsOnly: (Boolean) -> Unit,
    onSelectSortOrder: (DownloadsSortOrder) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val hasChanges = selectedTab != DownloadsTab.ALL ||
            (showCategories && (selectedCategory != CategoryIndex.Group.ALL || torrentsOnly)) ||
            sortOrder != DownloadsSortOrder.NEWEST

    val visibleStatusTabs = remember(selectedTab, tabCounts) {
        DownloadsTab.entries.filter { tab ->
            val count = tabCounts[tab] ?: 0
            tab == DownloadsTab.ALL || tab == selectedTab || count > 0
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.downloads_filter_sort_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold
                )
                if (hasChanges) {
                    TextButton(onClick = onReset) {
                        Text(stringResource(R.string.action_reset))
                    }
                }
            }

            // 1. Unified Status Filter
            if (visibleStatusTabs.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.downloads_filter_status),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        visibleStatusTabs.forEach { tab ->
                            val baseLabel = stringResource(downloadsTabLabelRes(tab))
                            val count = tabCounts[tab] ?: 0
                            val chipLabel = if (count > 0) {
                                "$baseLabel (${LocaleNumbers.integer(locale).format(count.toLong())})"
                            } else {
                                baseLabel
                            }
                            FilterChip(
                                selected = selectedTab == tab,
                                onClick = { onSelectTab(tab) },
                                shape = RoundedCornerShape(12.dp),
                                label = { Text(chipLabel) }
                            )
                        }
                    }
                }
            }

            // 2. Category / Format Filter
            if (showCategories && (categoryGroups.size > 1 || hasTorrents)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.downloads_filter_category),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        categoryGroups.forEach { group ->
                            FilterChip(
                                selected = selectedCategory == group,
                                onClick = { onSelectCategory(group) },
                                shape = RoundedCornerShape(12.dp),
                                label = { Text(stringResource(categoryLabelRes(group))) }
                            )
                        }
                        if (hasTorrents) {
                            FilterChip(
                                selected = torrentsOnly,
                                onClick = { onToggleTorrentsOnly(!torrentsOnly) },
                                shape = RoundedCornerShape(12.dp),
                                label = { Text(stringResource(R.string.torrent_filter_chip)) }
                            )
                        }
                    }
                }
            }

            // 3. Sort Order
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.downloads_sort_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val sortOptions = listOf(
                        DownloadsSortOrder.QUEUE_ORDER to R.string.downloads_sort_queue_order,
                        DownloadsSortOrder.NEWEST to R.string.downloads_sort_newest,
                        DownloadsSortOrder.LARGEST to R.string.downloads_sort_largest,
                        DownloadsSortOrder.NAME_ASC to R.string.downloads_sort_name,
                        DownloadsSortOrder.OLDEST to R.string.downloads_sort_oldest
                    )
                    sortOptions.forEach { (mode, labelRes) ->
                        FilterChip(
                            selected = sortOrder == mode,
                            onClick = { onSelectSortOrder(mode) },
                            shape = RoundedCornerShape(12.dp),
                            label = { Text(stringResource(labelRes)) }
                        )
                    }
                }
            }

            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                Text(stringResource(R.string.action_apply), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DeleteDownloadsConfirmDialog(
    items: List<DownloadEntity>,
    isClearAll: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (deleteFilesFromDevice: Boolean) -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val countStr = LocaleNumbers.integer(locale).format(items.size.toLong())
    var deleteFromDevice by rememberSaveable { mutableStateOf(false) }

    val title = when {
        isClearAll -> stringResource(R.string.downloads_clear_title, countStr)
        items.size > 1 -> stringResource(R.string.downloads_delete_batch_title, countStr)
        else -> stringResource(R.string.downloads_delete_title)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = title,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.downloads_delete_scope_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                DeleteScopeOptionRow(
                    selected = !deleteFromDevice,
                    title = stringResource(R.string.downloads_delete_list_only),
                    description = stringResource(R.string.downloads_delete_list_only_desc),
                    isDestructive = false,
                    onClick = { deleteFromDevice = false }
                )

                DeleteScopeOptionRow(
                    selected = deleteFromDevice,
                    title = stringResource(R.string.downloads_delete_with_files),
                    description = stringResource(R.string.downloads_delete_with_files_desc),
                    isDestructive = true,
                    onClick = { deleteFromDevice = true }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(deleteFromDevice) },
                colors = if (deleteFromDevice) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    stringResource(
                        if (isClearAll) R.string.action_clear_list else R.string.action_delete
                    )
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

@Composable
private fun DeleteScopeOptionRow(
    selected: Boolean,
    title: String,
    description: String,
    isDestructive: Boolean,
    onClick: () -> Unit
) {
    val accent = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val bgColor = if (selected) accent.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
    val borderColor = if (selected) accent.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(selectedColor = accent)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selected && isDestructive) accent else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun downloadStatusLabel(status: DownloadStatus): String = when (status) {
    DownloadStatus.QUEUED -> stringResource(R.string.downloads_tab_queued)
    DownloadStatus.ACTIVE -> stringResource(R.string.downloads_tab_active)
    DownloadStatus.PAUSED -> stringResource(R.string.downloads_tab_paused)
    DownloadStatus.VERIFYING -> stringResource(R.string.status_verifying_hash)
    DownloadStatus.PUBLISHING -> stringResource(R.string.status_publishing_file)
    DownloadStatus.COMPLETED -> stringResource(R.string.downloads_tab_completed)
    DownloadStatus.FAILED -> stringResource(R.string.downloads_tab_failed)
    DownloadStatus.CANCELLED -> stringResource(R.string.status_cancelled)
}

private fun categoryLabelRes(group: CategoryIndex.Group): Int = when (group) {
    CategoryIndex.Group.ALL -> R.string.downloads_tab_all
    CategoryIndex.Group.VIDEOS -> R.string.category_videos
    CategoryIndex.Group.AUDIO -> R.string.category_audio
    CategoryIndex.Group.DOCUMENTS -> R.string.category_documents
    CategoryIndex.Group.ARCHIVES -> R.string.category_archives
    CategoryIndex.Group.APKS -> R.string.category_apks
    CategoryIndex.Group.IMAGES -> R.string.category_images
    CategoryIndex.Group.OTHER -> R.string.category_other
}
internal enum class FileGlyphKind {
    VIDEO, AUDIO, APK, ARCHIVE, DOCUMENT, IMAGE, TORRENT, OTHER
}

internal fun resolveFileGlyphKind(
    fileName: String,
    category: FileCategory,
    isTorrentTask: Boolean
): FileGlyphKind {
    if (isTorrentTask || fileName.endsWith(".torrent", ignoreCase = true)) {
        return FileGlyphKind.TORRENT
    }
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when {
        category == FileCategory.APK || ext == "apk" -> FileGlyphKind.APK
        category == FileCategory.AUDIO || ext in setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav") -> FileGlyphKind.AUDIO
        category == FileCategory.VIDEO || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "ts", "m4v", "3gp") -> FileGlyphKind.VIDEO
        category == FileCategory.ARCHIVE || ext in setOf("zip", "rar", "7z", "tar", "gz", "xz", "bz2") -> FileGlyphKind.ARCHIVE
        category == FileCategory.IMAGE || ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "avif") -> FileGlyphKind.IMAGE
        category == FileCategory.DOCUMENT || ext in setOf("pdf", "doc", "docx", "txt", "epub", "xls", "xlsx", "ppt", "pptx") -> FileGlyphKind.DOCUMENT
        else -> FileGlyphKind.OTHER
    }
}
@Composable
internal fun CategoryGlyph(
    kind: FileGlyphKind,
    tint: Color,
    size: Dp = 20.dp
) {

    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            FileGlyphKind.AUDIO -> {
                val stemX1 = w * 0.36f
                val stemX2 = w * 0.78f
                val topY1 = h * 0.24f
                val topY2 = h * 0.16f
                val headY1 = h * 0.74f
                val headY2 = h * 0.66f
                drawLine(tint, Offset(stemX1, topY1), Offset(stemX1, headY1), strokeWidth = 1.9.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(stemX2, topY2), Offset(stemX2, headY2), strokeWidth = 1.9.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(stemX1, topY1), Offset(stemX2, topY2), strokeWidth = 2.4.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(tint, radius = w * 0.135f, center = Offset(w * 0.26f, headY1))
                drawCircle(tint, radius = w * 0.135f, center = Offset(w * 0.68f, headY2))
            }

            FileGlyphKind.VIDEO -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.10f, h * 0.18f),
                    size = Size(w * 0.80f, h * 0.64f),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    style = stroke
                )
                val playPath = Path().apply {
                    moveTo(w * 0.42f, h * 0.36f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.42f, h * 0.64f)
                    close()
                }
                drawPath(playPath, color = tint)
            }

            FileGlyphKind.APK -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.16f, h * 0.16f),
                    size = Size(w * 0.68f, h * 0.68f),
                    cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.31f), Offset(w * 0.50f, h * 0.63f), strokeWidth = 1.9.dp.toPx(), cap = StrokeCap.Round)
                val chevron = Path().apply {
                    moveTo(w * 0.36f, h * 0.51f)
                    lineTo(w * 0.50f, h * 0.66f)
                    lineTo(w * 0.64f, h * 0.51f)
                }
                drawPath(chevron, color = tint, style = stroke)
            }

            FileGlyphKind.ARCHIVE -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.16f, h * 0.14f),
                    size = Size(w * 0.68f, h * 0.72f),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.16f), Offset(w * 0.50f, h * 0.52f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.42f, h * 0.28f), Offset(w * 0.50f, h * 0.28f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.38f), Offset(w * 0.58f, h * 0.38f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.40f, h * 0.54f),
                    size = Size(w * 0.20f, h * 0.18f),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                )
            }

            FileGlyphKind.DOCUMENT -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.20f, h * 0.12f),
                    size = Size(w * 0.60f, h * 0.76f),
                    cornerRadius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx()),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.33f, h * 0.36f), Offset(w * 0.67f, h * 0.36f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.33f, h * 0.52f), Offset(w * 0.67f, h * 0.52f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.33f, h * 0.68f), Offset(w * 0.54f, h * 0.68f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
            }

            FileGlyphKind.IMAGE -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.14f, h * 0.18f),
                    size = Size(w * 0.72f, h * 0.64f),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    style = stroke
                )
                drawCircle(tint, radius = w * 0.08f, center = Offset(w * 0.34f, h * 0.36f))
                val hills = Path().apply {
                    moveTo(w * 0.20f, h * 0.74f)
                    lineTo(w * 0.42f, h * 0.52f)
                    lineTo(w * 0.56f, h * 0.64f)
                    lineTo(w * 0.68f, h * 0.48f)
                    lineTo(w * 0.80f, h * 0.74f)
                }
                drawPath(hills, color = tint, style = stroke)
            }

            FileGlyphKind.TORRENT -> {
                val magnet = Path().apply {
                    moveTo(w * 0.26f, h * 0.22f)
                    lineTo(w * 0.26f, h * 0.52f)
                    cubicTo(w * 0.26f, h * 0.80f, w * 0.74f, h * 0.80f, w * 0.74f, h * 0.52f)
                    lineTo(w * 0.74f, h * 0.22f)
                }
                drawPath(magnet, color = tint, style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round))
                drawLine(tint, Offset(w * 0.20f, h * 0.32f), Offset(w * 0.32f, h * 0.32f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.68f, h * 0.32f), Offset(w * 0.80f, h * 0.32f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
            }

            FileGlyphKind.OTHER -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.22f, h * 0.14f),
                    size = Size(w * 0.56f, h * 0.72f),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.36f, h * 0.50f), Offset(w * 0.64f, h * 0.50f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun PauseGlyph(color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val barWidth = w * 0.22f
        val barHeight = h * 0.64f
        val top = (h - barHeight) / 2f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.20f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.58f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
        )
    }
}

@Composable
private fun FilterSlidersGlyph(color: Color, size: Dp = 16.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = 1.7.dp.toPx()
        drawLine(color, Offset(w * 0.12f, h * 0.28f), Offset(w * 0.88f, h * 0.28f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.12f, h * 0.72f), Offset(w * 0.88f, h * 0.72f), strokeWidth = sw, cap = StrokeCap.Round)
        drawCircle(color, radius = w * 0.13f, center = Offset(w * 0.35f, h * 0.28f))
        drawCircle(color, radius = w * 0.13f, center = Offset(w * 0.67f, h * 0.72f))
    }
}

@Composable
private fun RangeSelectGlyph(color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = 1.9.dp.toPx()
        drawLine(color, Offset(w * 0.18f, h * 0.18f), Offset(w * 0.82f, h * 0.18f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.18f, h * 0.82f), Offset(w * 0.82f, h * 0.82f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.50f, h * 0.28f), Offset(w * 0.50f, h * 0.72f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.34f, h * 0.42f), Offset(w * 0.50f, h * 0.26f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.66f, h * 0.42f), Offset(w * 0.50f, h * 0.26f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.34f, h * 0.58f), Offset(w * 0.50f, h * 0.74f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.66f, h * 0.58f), Offset(w * 0.50f, h * 0.74f), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
private fun ClipboardPasteGlyph(color: Color, size: Dp = 15.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.20f, h * 0.22f),
            size = Size(w * 0.60f, h * 0.68f),
            cornerRadius = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx()),
            style = stroke
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.35f, h * 0.10f),
            size = Size(w * 0.30f, h * 0.18f),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
        )
    }
}

@Composable
private fun ScheduleClockGlyph(color: Color, size: Dp = 17.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = 1.8.dp.toPx()
        drawCircle(
            color = color,
            radius = minOf(w, h) * 0.40f,
            center = Offset(w * 0.5f, h * 0.5f),
            style = Stroke(width = sw)
        )
        drawLine(
            color = color,
            start = Offset(w * 0.5f, h * 0.5f),
            end = Offset(w * 0.5f, h * 0.28f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(w * 0.5f, h * 0.5f),
            end = Offset(w * 0.67f, h * 0.58f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickSmartScheduleSheet(
    settings: AppSettings,
    canScheduleExactAlarms: Boolean,
    pendingDownloadIds: List<Long>,
    onSave: (
        enabled: Boolean,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        stopAfterQueue: Boolean
    ) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var enabled by rememberSaveable {
        mutableStateOf(if (pendingDownloadIds.isNotEmpty()) true else settings.smartScheduleEnabled)
    }
    var startHour by rememberSaveable { mutableIntStateOf(settings.smartScheduleStartHour) }
    var startMinute by rememberSaveable { mutableIntStateOf(settings.smartScheduleStartMinute) }
    var endHour by rememberSaveable { mutableIntStateOf(settings.smartScheduleEndHour) }
    var endMinute by rememberSaveable { mutableIntStateOf(settings.smartScheduleEndMinute) }
    var stopAfterQueue by rememberSaveable { mutableStateOf(settings.smartScheduleStopAfterQueue) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    ScheduleClockGlyph(
                        color = MaterialTheme.colorScheme.primary,
                        size = 20.dp
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_smart_schedule_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Text(
                        text = stringResource(R.string.quick_schedule_sheet_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (pendingDownloadIds.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.38f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.quick_schedule_enable_toggle),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, h, m ->
                                startHour = h
                                startMinute = m
                            },
                            startHour,
                            startMinute,
                            true
                        ).show()
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_smart_schedule_start_time),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = formatScheduleClock(startHour, startMinute, locale),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Surface(
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, h, m ->
                                endHour = h
                                endMinute = m
                            },
                            endHour,
                            endMinute,
                            true
                        ).show()
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_smart_schedule_end_time),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = formatScheduleClock(endHour, endMinute, locale),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.ExtraBold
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
                    text = stringResource(R.string.settings_smart_schedule_stop_after_queue),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                Switch(checked = stopAfterQueue, onCheckedChange = { stopAfterQueue = it })
            }

            if (!canScheduleExactAlarms && (enabled || pendingDownloadIds.isNotEmpty())) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.4f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.settings_smart_schedule_exact_alarm_warning),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(0.38f)
                        .height(46.dp)
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
                Button(
                    onClick = {
                        onSave(enabled, startHour, startMinute, endHour, endMinute, stopAfterQueue)
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(0.62f)
                        .height(46.dp)
                ) {
                    val btnText = if (pendingDownloadIds.isNotEmpty()) {
                        stringResource(
                            R.string.quick_schedule_confirm_with_count,
                            LocaleNumbers.integer(locale).format(pendingDownloadIds.size.toLong())
                        )
                    } else {
                        stringResource(R.string.action_save)
                    }
                    Text(text = btnText, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun RecoveryItemCard(
    item: DownloadEntity,
    onResume: () -> Unit,
    onRevalidate: () -> Unit,
    onRestart: () -> Unit,
    onDiscard: () -> Unit,
    onRefreshInBrowser: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val diagnosisRes = when {
        item.status == DownloadStatus.PAUSED && item.pauseReason == PauseReason.PREEMPTED ->
            R.string.recovery_reason_preempted
        item.status == DownloadStatus.PAUSED && item.pauseReason == PauseReason.BATTERY ->
            R.string.pause_reason_battery
        item.status == DownloadStatus.PAUSED && item.pauseReason == PauseReason.NETWORK ->
            R.string.pause_reason_network
        item.status == DownloadStatus.PAUSED ->
            R.string.recovery_reason_interrupted
        item.errorClass == ErrorClass.AUTH ->
            R.string.recovery_reason_expired
        item.errorClass == ErrorClass.TRANSIENT ->
            R.string.recovery_reason_retryable
        else ->
            R.string.recovery_reason_permanent
    }

    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
            }
            UdmFileNameText(name = item.fileName, modifier = Modifier.weight(1f))
            StatusBadge(status = item.status, label = downloadStatusLabel(item.status))
        }

        Text(
            text = stringResource(diagnosisRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Text(
            text = ByteFormat.formatProgress(item.downloadedBytes, item.totalBytes, locale),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = onResume) { Text(stringResource(R.string.common_resume)) }
            TextButton(onClick = onRevalidate) { Text(stringResource(R.string.action_revalidate)) }
            TextButton(onClick = onRestart) { Text(stringResource(R.string.action_restart)) }
            if (item.errorClass == ErrorClass.AUTH) {
                TextButton(onClick = onRefreshInBrowser) { Text(stringResource(R.string.action_refresh_url)) }
            }
            TextButton(onClick = onDiscard) { Text(stringResource(R.string.action_discard)) }
        }
    }
}
internal fun formatCompactFileName(rawName: String, maxChars: Int = 32): String {
    val trimmed = rawName.trim()
    val totalCodePoints = trimmed.codePointCount(0, trimmed.length)
    if (totalCodePoints <= maxChars) return trimmed

    val dotIdx = trimmed.lastIndexOf('.')
    val extLen = if (dotIdx > 0 && dotIdx < trimmed.length - 1) trimmed.length - dotIdx else 0
    val suffixTarget = (extLen + 9).coerceIn(11, 16).coerceAtMost(maxChars - 10)
    val prefixTarget = (maxChars - suffixTarget - 1).coerceAtLeast(8)

    val prefixEnd = trimmed.offsetByCodePoints(0, prefixTarget)
    val suffixStart = trimmed.offsetByCodePoints(trimmed.length, -suffixTarget)
    if (prefixEnd >= suffixStart) return trimmed

    val prefix = trimmed.substring(0, prefixEnd).trimEnd('.', ' ', '-', '_')
    val suffix = trimmed.substring(suffixStart).trimStart(' ')
    if (prefix.isEmpty() || suffix.isEmpty()) return trimmed
    return "$prefix…$suffix"
}

@Composable
fun DownloadItemCard(
    item: DownloadEntity,
    speedBps: Long,
    liveDownloadedBytes: Long? = null,
    publishFraction: Float? = null,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onRevalidate: () -> Unit,
    onRestart: () -> Unit,
    onCancel: () -> Unit,
    onSchedule: (() -> Unit)? = null,
    onUnschedule: (() -> Unit)? = null,
    onDelete: () -> Unit,
    onVerify: () -> Unit,
    onRefreshInBrowser: () -> Unit,
    onPreviewArchive: () -> Unit = {},
    torrentTask: TorrentTaskEntity? = null,
    torrentLive: TorrentLiveState? = null,
    onEditTorrent: () -> Unit = {},
    onStopSeedingNow: () -> Unit = {},
    onOpen: () -> Unit = {},
    onShare: () -> Unit = {},
    isSelected: Boolean = false,
    selectionMode: Boolean = false,
    onToggleSelect: () -> Unit = {},
    onLongPressSelect: () -> Unit = {},
    onOpenDetails: () -> Unit = {}
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val locale = ContextLocale.of(context)
    val tokens = TylosTheme.tokens
    val clipboardUrlLabel = stringResource(R.string.clipboard_label_url)

    var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded && !selectionMode) 180f else 0f,
        label = "chevronRotation"
    )

    val isPausing = !item.status.isTerminal &&
            item.status != DownloadStatus.PAUSED &&
            item.requestedAction == RequestedAction.PAUSE
    val isCancelling = !item.status.isTerminal &&
            item.requestedAction == RequestedAction.CANCEL

    val effectiveDownloadedBytes = if (item.status == DownloadStatus.ACTIVE && liveDownloadedBytes != null) {
        maxOf(item.downloadedBytes, liveDownloadedBytes)
    } else {
        item.downloadedBytes
    }

    val fraction: Float? = item.totalBytes?.takeIf { it > 0L }?.let {
        (effectiveDownloadedBytes.toFloat() / it.toFloat()).coerceIn(0f, 1f)
    }
    val percentText: String? = fraction?.let {
        val pct = (it * 100f).toInt().coerceIn(0, 100)
        BidiText.ltr("${LocaleNumbers.integer(locale).format(pct.toLong())}%")
    }

    val statusColor = tokens.statusColor(item.status)
    val glyphKind = remember(item.fileName, item.category, torrentTask) {
        resolveFileGlyphKind(item.fileName, item.category, torrentTask != null)
    }
    val isArchive = remember(item.fileName, item.mimeType) {
        ArchiveFormatDetector.isAnyKnownArchiveFile(item.fileName, item.mimeType)
    }
    val isAutoSegmented = item.supportsRange &&
            item.validatorType.allowsSegmentation &&
            item.connectionCount == 0 &&
            (item.totalBytes ?: 0L) >= 2L * 1024L * 1024L
    val visualSegments = if (item.supportsRange && item.validatorType.allowsSegmentation) {
        when {
            isAutoSegmented -> 4
            item.connectionCount == 0 -> 1
            else -> item.connectionCount.coerceIn(1, NetworkModule.MAX_CONNECTIONS_PER_HOST)
        }
    } else {
        1
    }

    val torrentPhase = torrentLive?.phase ?: torrentTask?.let { TorrentPhase.fromRaw(it.torrentPhase) }
    val effectiveSpeedBps = if (torrentLive != null && torrentLive.downloadRateBytesPerSec > 0L) {
        torrentLive.downloadRateBytesPerSec
    } else {
        speedBps
    }
    val cardShape = RoundedCornerShape(tokens.cardCornerRadius)
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)
    } else {
        MaterialTheme.colorScheme.surface
    }
    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    }

    Surface(
        shape = cardShape,
        color = containerColor,
        tonalElevation = if (isSelected) 2.dp else 1.dp,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .animateContentSize()
            .combinedClickable(
                onClick = {
                    when {
                        selectionMode -> onToggleSelect()
                        item.status == DownloadStatus.COMPLETED && isArchive -> onPreviewArchive()
                        item.status == DownloadStatus.COMPLETED -> onOpen()
                        else -> expanded = !expanded
                    }
                },
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPressSelect()
                }
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            // Compact Primary Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Leading Category Glyph OR Clean Single-Layer Selection Circle
                if (selectionMode) {
                    Box(
                        modifier = Modifier.size(38.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.primary
                                    else Color.Transparent
                                )
                                .border(
                                    width = 2.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(statusColor.copy(alpha = 0.13f))
                            .border(
                                width = 1.dp,
                                color = statusColor.copy(alpha = 0.28f),
                                shape = RoundedCornerShape(13.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        CategoryGlyph(
                            kind = glyphKind,
                            tint = statusColor,
                            size = 19.dp
                        )
                    }
                }
                // Title & Compact Meta Subtitle
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val displayedTitle = remember(item.fileName, expanded, selectionMode) {
                        if (expanded && !selectionMode) {
                            BidiText.auto(item.fileName)
                        } else {
                            BidiText.auto(formatCompactFileName(item.fileName))
                        }
                    }
                    Text(
                        text = displayedTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (expanded && !selectionMode) 4 else 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val sizePart = if (item.status == DownloadStatus.COMPLETED) {
                            ByteFormat.format(item.totalBytes ?: effectiveDownloadedBytes, locale)
                        } else {
                            buildString {
                                append(ByteFormat.formatProgress(effectiveDownloadedBytes, item.totalBytes, locale))
                                if (percentText != null) {
                                    append(" • ")
                                    append(percentText)
                                }
                            }
                        }

                        Text(
                            text = sizePart,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )

                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )

                        val statusMeta = when (item.status) {
                            DownloadStatus.ACTIVE -> when {
                                isCancelling -> stringResource(R.string.status_cancelling)
                                isPausing -> stringResource(R.string.status_pausing)
                                torrentPhase == TorrentPhase.SEEDING -> stringResource(R.string.torrent_phase_seeding)
                                else -> {
                                    val etaStr = item.totalBytes?.let { total ->
                                        TimeFormat.etaMillis((total - effectiveDownloadedBytes).coerceAtLeast(0L), effectiveSpeedBps)
                                            ?.let { " • ${DurationFormat.compact(it, locale)}" }
                                    }.orEmpty()
                                    "${SpeedFormat.format(effectiveSpeedBps, locale)}$etaStr"
                                }
                            }
                            else -> downloadStatusLabel(item.status)
                        }
                        Text(
                            text = statusMeta,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Compact Quick Action + Expand Arrow
                if (!selectionMode) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        when (item.status) {
                            DownloadStatus.COMPLETED -> {
                                val quickLabelRes = when {
                                    isArchive -> R.string.archive_action_extract_short
                                    glyphKind == FileGlyphKind.AUDIO -> R.string.action_play
                                    glyphKind == FileGlyphKind.VIDEO -> R.string.action_watch
                                    glyphKind == FileGlyphKind.APK -> R.string.action_install
                                    else -> R.string.action_open
                                }
                                FilledTonalButton(
                                    onClick = { if (isArchive) onPreviewArchive() else onOpen() },
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    if (glyphKind == FileGlyphKind.AUDIO || glyphKind == FileGlyphKind.VIDEO) {
                                        Icon(
                                            imageVector = Icons.Default.PlayArrow,
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(Modifier.width(2.dp))
                                    }
                                    Text(
                                        text = stringResource(quickLabelRes),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1
                                    )
                                }
                            }

                            DownloadStatus.ACTIVE -> {
                                if (torrentTask != null && torrentPhase == TorrentPhase.SEEDING) {
                                    FilledTonalButton(
                                        onClick = onStopSeedingNow,
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.action_save),
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1
                                        )
                                    }
                                } else {
                                    FilledTonalIconButton(
                                        onClick = onPause,
                                        enabled = !isPausing && !isCancelling,
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        PauseGlyph(color = MaterialTheme.colorScheme.primary, size = 15.dp)
                                    }
                                }
                            }

                            DownloadStatus.QUEUED, DownloadStatus.PAUSED -> {
                                FilledTonalIconButton(
                                    onClick = onResume,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.PlayArrow,
                                        contentDescription = stringResource(R.string.common_resume),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            DownloadStatus.FAILED -> {
                                FilledTonalIconButton(
                                    onClick = onRetry,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = stringResource(R.string.common_retry),
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }

                            else -> Unit
                        }

                        IconButton(
                            onClick = { expanded = !expanded },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = stringResource(R.string.action_more_options),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .size(20.dp)
                                    .rotate(chevronRotation)
                            )
                        }
                    }
                }
            }

            // Progress Bar for Non-Terminal Transfers
            if (!item.status.isTerminal) {
                val isTorrentIndeterminate = torrentPhase == TorrentPhase.FETCHING_METADATA ||
                        torrentPhase == TorrentPhase.CHECKING ||
                        torrentPhase == TorrentPhase.PUBLISHING
                val isIndeterminateBusy = item.status == DownloadStatus.VERIFYING ||
                        (item.status == DownloadStatus.PUBLISHING && publishFraction == null) ||
                        (item.status == DownloadStatus.ACTIVE && (isTorrentIndeterminate || (torrentTask == null && effectiveDownloadedBytes == 0L)))

                if (item.status == DownloadStatus.PUBLISHING && publishFraction != null) {
                    val pubProgress = publishFraction.coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { pubProgress },
                        color = statusColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape)
                    )
                    Text(
                        text = "${stringResource(R.string.status_publishing_file)} ${PercentFormat.format(pubProgress, locale)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor
                    )
                } else if (isIndeterminateBusy) {
                    LinearProgressIndicator(
                        color = statusColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape)
                    )
                    Text(
                        text = stringResource(
                            when {
                                isCancelling -> R.string.status_cancelling
                                isPausing -> R.string.status_pausing
                                item.status == DownloadStatus.VERIFYING -> R.string.status_verifying_hash
                                item.status == DownloadStatus.PUBLISHING || torrentPhase == TorrentPhase.PUBLISHING -> R.string.torrent_phase_publishing
                                torrentPhase == TorrentPhase.FETCHING_METADATA -> R.string.torrent_phase_fetching_metadata
                                torrentPhase == TorrentPhase.CHECKING -> R.string.torrent_phase_checking
                                else -> R.string.status_connecting_probe
                            }
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor
                    )
                } else {
                    UdmProgressBar(
                        fraction = if (item.status == DownloadStatus.ACTIVE) fraction else (fraction ?: 0f),
                        indicatorColor = statusColor,
                        segmentCount = visualSegments
                    )
                }
            }

            // Torrent Peer/Upload Telemetry
            if (torrentTask != null && (!item.status.isTerminal || expanded)) {
                val nf = remember(locale) { LocaleNumbers.integer(locale) }
                val seedCount = torrentLive?.seeders ?: torrentTask.seeders
                val peerCount = torrentLive?.peers ?: torrentTask.peers
                val uploadRate = torrentLive?.uploadRateBytesPerSec ?: torrentTask.uploadRateBytesPerSec
                val uploadedBytes = torrentLive?.uploadedBytes ?: torrentTask.uploadedBytes
                val selectedCount = torrentTask.selectedFileCount
                val totalFiles = torrentTask.fileCount

                val torrentMetaLine = buildString {
                    append(stringResource(R.string.torrent_badge))
                    if (totalFiles > 0) {
                        append(" • ")
                        append(nf.format(selectedCount.toLong()))
                        append("/")
                        append(nf.format(totalFiles.toLong()))
                    }
                    if (item.status == DownloadStatus.ACTIVE || seedCount > 0 || peerCount > 0) {
                        append(" • ")
                        append(
                            stringResource(
                                R.string.torrent_peers_summary,
                                nf.format(seedCount.toLong()),
                                nf.format(peerCount.toLong())
                            )
                        )
                    }
                    if (uploadRate > 0L || uploadedBytes > 0L) {
                        append(" • ")
                        append(
                            stringResource(
                                R.string.torrent_upload_summary,
                                SpeedFormat.format(uploadRate, locale),
                                ByteFormat.format(uploadedBytes, locale)
                            )
                        )
                    }
                    if (torrentLive != null && torrentLive.shareRatio > 0f) {
                        append(" • ")
                        append(
                            stringResource(
                                R.string.torrent_ratio_summary,
                                BidiText.ltr("%.2f".format(torrentLive.shareRatio))
                            )
                        )
                    }
                }
                Text(
                    text = torrentMetaLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Error / Quota / Schedule / Battery / Network Notice
            if (item.status == DownloadStatus.FAILED && !item.errorCode.isNullOrBlank()) {
                Text(
                    text = "Error: ${BidiText.ltr(item.errorCode)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val pauseNoteRes = if (item.status == DownloadStatus.PAUSED) {
                when (item.pauseReason) {
                    PauseReason.QUOTA_EXCEEDED -> R.string.pause_reason_quota_exceeded
                    PauseReason.SCHEDULE_WINDOW -> R.string.pause_reason_schedule_window
                    PauseReason.BATTERY -> R.string.pause_reason_battery
                    PauseReason.NETWORK -> R.string.pause_reason_network
                    else -> null
                }
            } else {
                null
            }
            if (pauseNoteRes != null) {
                Text(
                    text = stringResource(pauseNoteRes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // Collapsible Secondary Actions Drawer
            AnimatedVisibility(
                visible = expanded && !selectionMode,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (torrentTask == null) {
                            val streamSummary = when {
                                isAutoSegmented -> stringResource(
                                    R.string.downloads_meta_streams_range,
                                    stringResource(R.string.connections_auto)
                                )
                                visualSegments > 1 -> stringResource(
                                    R.string.downloads_meta_streams_range,
                                    LocaleNumbers.integer(locale).format(visualSegments.toLong())
                                )
                                else -> stringResource(R.string.downloads_meta_stream_direct)
                            }
                            val hostSummary = item.host.takeIf { it.isNotBlank() }?.let { " • ${LatinText.host(it)}" }.orEmpty()
                            Text(
                                text = "$streamSummary$hostSummary",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp)
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }

                        Surface(
                            onClick = onOpenDetails,
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.11f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
                        ) {
                            Text(
                                text = stringResource(R.string.download_details_open),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                        verticalArrangement = Arrangement.Center
                    ) {
                        when (item.status) {
                            DownloadStatus.ACTIVE -> {
                                if (torrentTask != null && torrentPhase == TorrentPhase.SEEDING) {
                                    TextButton(onClick = onStopSeedingNow) {
                                        Text(stringResource(R.string.torrent_action_stop_seeding_now))
                                    }
                                }
                                if (torrentTask != null) {
                                    TextButton(onClick = onEditTorrent) {
                                        Text(stringResource(R.string.torrent_action_files_controls))
                                    }
                                }
                                TextButton(
                                    onClick = onPause,
                                    enabled = !isPausing && !isCancelling
                                ) {
                                    Text(
                                        stringResource(
                                            if (isPausing) R.string.status_pausing else R.string.common_pause
                                        )
                                    )
                                }
                                if (onSchedule != null && !isPausing && !isCancelling) {
                                    TextButton(onClick = onSchedule) {
                                        Text(stringResource(R.string.action_schedule))
                                    }
                                }
                                TextButton(onClick = onCancel) {
                                    Text(
                                        stringResource(
                                            if (isCancelling) R.string.status_cancelling else R.string.common_cancel
                                        )
                                    )
                                }
                                TextButton(onClick = {
                                    TechnicalClipboard.copyTechnical(
                                        context = context,
                                        label = clipboardUrlLabel,
                                        rawValue = item.url,
                                        kind = TechnicalClipboard.Kind.URL
                                    )
                                }) {
                                    Text(stringResource(R.string.action_copy_link))
                                }
                            }

                            DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING -> {
                                TextButton(onClick = onCancel) {
                                    Text(
                                        stringResource(
                                            if (isCancelling) R.string.status_cancelling else R.string.common_cancel
                                        )
                                    )
                                }
                                TextButton(onClick = {
                                    TechnicalClipboard.copyTechnical(
                                        context = context,
                                        label = clipboardUrlLabel,
                                        rawValue = item.url,
                                        kind = TechnicalClipboard.Kind.URL
                                    )
                                }) {
                                    Text(stringResource(R.string.action_copy_link))
                                }
                            }

                            DownloadStatus.QUEUED, DownloadStatus.PAUSED -> {
                                TextButton(onClick = onResume) {
                                    Text(stringResource(R.string.common_resume))
                                }
                                if (item.status == DownloadStatus.PAUSED && item.pauseReason == PauseReason.SCHEDULE_WINDOW) {
                                    if (onUnschedule != null) {
                                        TextButton(onClick = onUnschedule) {
                                            Text(stringResource(R.string.action_unschedule))
                                        }
                                    }
                                } else if (onSchedule != null) {
                                    TextButton(onClick = onSchedule) {
                                        Text(stringResource(R.string.action_schedule))
                                    }
                                }
                                if (torrentTask != null) {
                                    TextButton(onClick = onEditTorrent) {
                                        Text(stringResource(R.string.torrent_action_files_controls))
                                    }
                                } else {
                                    TextButton(onClick = onRevalidate) {
                                        Text(stringResource(R.string.action_revalidate))
                                    }
                                }
                                TextButton(onClick = onCancel) {
                                    Text(stringResource(R.string.common_cancel))
                                }
                                TextButton(onClick = {
                                    TechnicalClipboard.copyTechnical(
                                        context = context,
                                        label = clipboardUrlLabel,
                                        rawValue = item.url,
                                        kind = TechnicalClipboard.Kind.URL
                                    )
                                }) {
                                    Text(stringResource(R.string.action_copy_link))
                                }
                                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.action_delete),
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            DownloadStatus.FAILED -> {
                                TextButton(onClick = onRetry) {
                                    Text(stringResource(R.string.common_retry))
                                }
                                if (onSchedule != null) {
                                    TextButton(onClick = onSchedule) {
                                        Text(stringResource(R.string.action_schedule))
                                    }
                                }
                                TextButton(onClick = onRefreshInBrowser) {
                                    Text(stringResource(R.string.action_refresh_url))
                                }
                                TextButton(onClick = onRevalidate) {
                                    Text(stringResource(R.string.action_revalidate))
                                }
                                TextButton(onClick = {
                                    TechnicalClipboard.copyTechnical(
                                        context = context,
                                        label = clipboardUrlLabel,
                                        rawValue = item.url,
                                        kind = TechnicalClipboard.Kind.URL
                                    )
                                }) {
                                    Text(stringResource(R.string.action_copy_link))
                                }
                                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.action_delete),
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            DownloadStatus.COMPLETED -> {
                                if (isArchive) {
                                    TextButton(onClick = onOpen) {
                                        Text(stringResource(R.string.action_open))
                                    }
                                }
                                TextButton(onClick = onShare) {
                                    Icon(
                                        Icons.Default.Share,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.files_share))
                                }
                                TextButton(onClick = onVerify) {
                                    Text(stringResource(R.string.action_verify_hash))
                                }
                                TextButton(onClick = {
                                    TechnicalClipboard.copyTechnical(
                                        context = context,
                                        label = clipboardUrlLabel,
                                        rawValue = item.url,
                                        kind = TechnicalClipboard.Kind.URL
                                    )
                                }) {
                                    Text(stringResource(R.string.action_copy_link))
                                }
                                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.action_delete),
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            else -> {
                                TextButton(onClick = onRestart) {
                                    Text(stringResource(R.string.action_restart))
                                }
                                TextButton(onClick = {
                                    TechnicalClipboard.copyTechnical(
                                        context = context,
                                        label = clipboardUrlLabel,
                                        rawValue = item.url,
                                        kind = TechnicalClipboard.Kind.URL
                                    )
                                }) {
                                    Text(stringResource(R.string.action_copy_link))
                                }
                                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.action_delete),
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddDownloadDialog(
    initialUrl: String,
    initialFileName: String = "",
    initialUserAgent: String? = null,
    initialReferer: String? = null,
    initialOriginHost: String? = null,
    initialCookie: String? = null,
    initialIsPrivate: Boolean = false,
    viewModel: TylosViewModel,
    onOpenMagnet: (String) -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val clipboardEmptyMsg = stringResource(R.string.browser_clipboard_empty)
    val settings by viewModel.settings.collectAsState()
    val maxConnections = NetworkModule.MAX_CONNECTIONS_PER_HOST
    val sanitizedInitialName = remember(initialFileName) {
        if (initialFileName.isNotBlank()) FileNameSanitizer.sanitize(initialFileName) else ""
    }

    var url by rememberSaveable { mutableStateOf(initialUrl) }
    var fileName by rememberSaveable { mutableStateOf(sanitizedInitialName) }
    var userEditedFileName by rememberSaveable { mutableStateOf(sanitizedInitialName.isNotBlank()) }
    var connections by rememberSaveable {
        mutableFloatStateOf(settings.defaultConnectionsPerDownload.coerceIn(0, maxConnections).toFloat())
    }
    var speedLimitKbps by rememberSaveable { mutableStateOf("") }
    var expectedSha256 by rememberSaveable { mutableStateOf("") }
    var allowHttp by rememberSaveable { mutableStateOf(settings.allowInsecureHttp) }
    var attachCookies by rememberSaveable { mutableStateOf(!initialCookie.isNullOrBlank()) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var duplicateCount by remember { mutableIntStateOf(0) }

    val outsideScheduleNow = remember(
        settings.smartScheduleEnabled,
        settings.smartScheduleStartHour,
        settings.smartScheduleStartMinute,
        settings.smartScheduleEndHour,
        settings.smartScheduleEndMinute
    ) {
        settings.smartScheduleEnabled && !viewModel.isWithinSmartScheduleNow(settings)
    }
    var enqueueMode by rememberSaveable {
        mutableStateOf(if (outsideScheduleNow) EnqueueMode.SCHEDULE_QUEUE else EnqueueMode.START_NOW)
    }
    val scheduleWindowLabel = if (settings.smartScheduleEnabled) {
        "${formatScheduleClock(settings.smartScheduleStartHour, settings.smartScheduleStartMinute, locale)}–${
            formatScheduleClock(settings.smartScheduleEndHour, settings.smartScheduleEndMinute, locale)
        }"
    } else null

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val advancedArrowRotation by animateFloatAsState(
        targetValue = if (showAdvanced) 180f else 0f,
        label = "advancedArrowRotation"
    )
    val isHttp = url.trim().startsWith("http://", ignoreCase = true)
    val isMagnet = MagnetUriParser.isMagnetUri(url)

    LaunchedEffect(
        url,
        settings.autoRenameEnabled,
        settings.autoRenameExtractUrlParams,
        settings.autoRenamePattern
    ) {
        val trimmed = url.trim()
        if (trimmed.isNotBlank()) {
            duplicateCount = viewModel.checkPreProbeDuplicates(trimmed).size
            if (!userEditedFileName) {
                val guessed = viewModel.inferInitialFileName(trimmed)
                if (guessed.isNotBlank()) {
                    fileName = guessed
                }
            }
        } else {
            duplicateCount = 0
            if (!userEditedFileName) {
                fileName = ""
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Sheet Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.add_download_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold
                )
                if (url.isBlank()) {
                    FilledTonalButton(
                        onClick = {
                            val pasted = viewModel.readClipboardUrlOnUserTap()
                            if (!pasted.isNullOrBlank()) {
                                url = pasted
                            } else {
                                viewModel.showBanner(clipboardEmptyMsg)
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.action_paste),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                } else {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.common_close),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // Primary URL Field
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.label_url)) },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.hint_enter_url),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    trailingIcon = if (url.isNotEmpty()) {
                        {
                            IconButton(
                                onClick = { url = "" },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.action_clear),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // File Name Field
            OutlinedTextField(
                value = fileName,
                onValueChange = {
                    fileName = it
                    userEditedFileName = it.isNotBlank()
                },
                label = { Text(stringResource(R.string.label_file_name)) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                trailingIcon = if (fileName.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = {
                                fileName = ""
                                userEditedFileName = false
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.action_clear),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                } else null,
                modifier = Modifier.fillMaxWidth()
            )

            // Contextual Warnings & Session Cookies
            if (duplicateCount > 0) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.warning_duplicate_url),
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            if (isHttp) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.warning_insecure_http),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(checked = allowHttp, onCheckedChange = { allowHttp = it })
                    }
                }
            }

            if (!initialCookie.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.label_attach_session_cookies),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = attachCookies, onCheckedChange = { attachCookies = it })
                }
            }

            if (initialIsPrivate) {
                Text(
                    text = stringResource(R.string.warning_private_download_disk),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }

            // Collapsible Advanced Options Accordion
            if (!isMagnet) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.38f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAdvanced = !showAdvanced }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Settings,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(17.dp)
                                )
                                Text(
                                    text = stringResource(R.string.add_advanced_options),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                val summary = if (connections.toInt() == 0) {
                                    stringResource(R.string.connections_auto)
                                } else {
                                    stringResource(
                                        R.string.add_advanced_summary,
                                        LocaleNumbers.integer(locale).format(connections.toInt().toLong())
                                    )
                                }
                                Text(
                                    text = summary,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .rotate(advancedArrowRotation)
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = showAdvanced,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp)
                                    .padding(bottom = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                )

                                Column {
                                    Text(
                                        text = "${stringResource(R.string.label_connections)}: ${
                                            if (connections.toInt() == 0) stringResource(R.string.connections_auto)
                                            else LocaleNumbers.integer(locale).format(connections.toInt().toLong())
                                        }",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Slider(
                                        value = connections,
                                        onValueChange = { connections = it },
                                        valueRange = 0f..maxConnections.toFloat(),
                                        steps = (maxConnections - 1).coerceAtLeast(0)
                                    )
                                }

                                OutlinedTextField(
                                    value = speedLimitKbps,
                                    onValueChange = { speedLimitKbps = it.filter { ch -> ch.isDigit() } },
                                    label = { Text(stringResource(R.string.label_speed_limit_kbps)) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )

                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    OutlinedTextField(
                                        value = expectedSha256,
                                        onValueChange = { expectedSha256 = it },
                                        label = { Text(stringResource(R.string.label_expected_sha256)) },
                                        singleLine = true,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!isMagnet) {
                EnqueueModeSelector(
                    selectedMode = enqueueMode,
                    smartScheduleEnabled = settings.smartScheduleEnabled,
                    scheduleWindowLabel = scheduleWindowLabel,
                    onSelect = { enqueueMode = it }
                )
            }

            // Bottom Action Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(0.38f)
                        .height(48.dp)
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
                val confirmLabelRes = when {
                    isMagnet -> R.string.torrent_action_start
                    enqueueMode == EnqueueMode.ADD_PAUSED -> R.string.enqueue_action_add_paused
                    enqueueMode == EnqueueMode.SCHEDULE_QUEUE -> R.string.enqueue_action_schedule
                    else -> R.string.action_start
                }
                Button(
                    enabled = url.isNotBlank() && (isMagnet || !isHttp || allowHttp),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(0.62f)
                        .height(48.dp),
                    onClick = {
                        if (isMagnet) {
                            onOpenMagnet(url.trim())
                            onDismiss()
                            return@Button
                        }
                        val sanitizedName = fileName.takeIf { it.isNotBlank() }?.let { FileNameSanitizer.sanitize(it) }
                        val effectiveCustomName = when {
                            userEditedFileName -> sanitizedName
                            settings.autoRenameEnabled -> null
                            else -> sanitizedName
                        }
                        viewModel.enqueueDownload(
                            rawUrl = url,
                            customFileName = effectiveCustomName,
                            connections = connections.toInt().coerceIn(0, maxConnections),
                            speedLimitKbps = speedLimitKbps.toLongOrNull() ?: 0L,
                            expectedSha256 = expectedSha256,
                            allowInsecureHttp = allowHttp,
                            userAgent = initialUserAgent,
                            referer = initialReferer,
                            originHost = initialOriginHost,
                            cookie = if (attachCookies) initialCookie else null,
                            isPrivate = initialIsPrivate,
                            enqueueMode = enqueueMode
                        )
                        onDismiss()
                    }
                ) {
                    Text(
                        text = stringResource(confirmLabelRes),
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}
