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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
import com.udm.network.NativeProxyController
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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fileNotAccessibleMsg = stringResource(R.string.files_not_accessible)
    val detail = allDownloads.firstOrNull { it.id == targetId }
    if (detail != null) {
        val detailState = remember(targetId) { mutableStateOf(detail) }
        LaunchedEffect(detail) {
            if (detailState.value != detail) {
                detailState.value = detail
            }
        }
        val settingsState = remember(targetId) { mutableStateOf(settings) }
        LaunchedEffect(settings) {
            if (settingsState.value != settings) {
                settingsState.value = settings
            }
        }
        val destinationLabel = remember(detail.destinationTreeUri) {
            viewModel.resolveDestinationDisplayName(detail.destinationTreeUri)
        }
        val destinationLabelState = remember(targetId) { mutableStateOf(destinationLabel) }
        LaunchedEffect(destinationLabel) {
            if (destinationLabelState.value != destinationLabel) {
                destinationLabelState.value = destinationLabel
            }
        }
        val currentOnDismiss = androidx.compose.runtime.rememberUpdatedState(onDismiss)
        val currentOnNavigateToBrowser = androidx.compose.runtime.rememberUpdatedState(onNavigateToBrowser)
        val currentFileNotAccessibleMsg = androidx.compose.runtime.rememberUpdatedState(fileNotAccessibleMsg)
        val stableOnDismiss = remember(targetId) {
            { currentOnDismiss.value() }
        }

        val hostState = remember(targetId, viewModel) {
            DownloadDetailsHostState(
                itemState = detailState,
                settingsState = settingsState,
                destinationLabelState = destinationLabelState,
                speedFlow = viewModel.liveSpeeds.map { it[targetId] ?: 0L }.distinctUntilChanged(),
                liveBytesFlow = viewModel.liveBytes.map { it[targetId] }.distinctUntilChanged(),
                segmentsFlow = viewModel.observeSegments(targetId),
                onRename = { viewModel.renameDownloadIfEditable(targetId, it) },
                onChangeUrl = { viewModel.updateDownloadSourceUrlIfEditable(targetId, it) },
                onRefreshUrl = {
                    currentOnDismiss.value()
                    val current = detailState.value
                    val targetPage = current.originPageUrl?.takeIf { it.isNotBlank() } ?: current.url
                    viewModel.requestOpenInBrowser(targetPage, refreshDownloadId = targetId)
                    currentOnNavigateToBrowser.value()
                },
                onChangeConnections = { viewModel.updateDownloadConnectionsIfEditable(targetId, it) },
                onChangeSpeedLimitKbps = { viewModel.updateDownloadSpeedLimitIfEditable(targetId, it) },
                onVerify = { viewModel.verifyFileSha256(detailState.value) },
                onShare = {
                    val current = detailState.value
                    scope.launch {
                        val shareIntent = viewModel.buildShareFileIntent(current)
                        if (shareIntent != null) {
                            runCatching {
                                val chooser = Intent.createChooser(shareIntent, current.fileName)
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                context.startActivity(chooser)
                            }.onFailure {
                                viewModel.showBanner(currentFileNotAccessibleMsg.value)
                            }
                        } else {
                            viewModel.showBanner(currentFileNotAccessibleMsg.value)
                        }
                    }
                }
            )
        }

        DownloadDetailsSheet(
            hostState = hostState,
            onDismiss = stableOnDismiss
        )
    } else {
        LaunchedEffect(targetId) { onDismiss() }
    }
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
    scheduleStartLabel: String? = null,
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
        scheduleStartLabel = scheduleStartLabel,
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
    onDismiss: () -> Unit,
    initialOriginPageUrl: String? = null,
    initialReferer: String? = null,
    initialUserAgent: String? = null,
    initialCookiesByUrl: Map<String, String> = emptyMap()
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
                        enqueueMode = enqueueMode,
                        originPageUrl = initialOriginPageUrl,
                        referer = initialReferer,
                        userAgent = initialUserAgent,
                        cookiesByUrl = initialCookiesByUrl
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
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }

    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var lastSelectionAnchorId by remember { mutableStateOf<Long?>(null) }
    var pendingDelete by remember { mutableStateOf<DeleteDialogRequest?>(null) }
    var pendingScheduleIds by remember { mutableStateOf<List<Long>?>(null) }
    var detailsTargetId by rememberSaveable { mutableStateOf<Long?>(null) }
    val listState = rememberLazyListState()
    var lastReorderMoveUp by remember { mutableStateOf<Boolean?>(null) }
    var lastReorderAtMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(searchExpanded) {
        if (searchExpanded) {
            delay(80)
            runCatching { searchFocusRequester.requestFocus() }
        }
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
    val groupingEnabled = settings.groupRelatedDownloads && selectedTab != DownloadsTab.RECOVERY
    val displayEntries = remember(displayed, groupingEnabled) {
        if (groupingEnabled) RelatedDownloadsGrouper.group(displayed) else emptyList()
    }
    var expandedGroupKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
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
                        val selectedSizeSummary = remember(selectedEntities, locale) {
                            var totalKnown = 0L
                            var unknownCount = 0
                            for (entity in selectedEntities) {
                                val size = entity.totalBytes?.takeIf { it > 0L }
                                    ?: entity.downloadedBytes.takeIf { it > 0L && entity.status == DownloadStatus.COMPLETED }
                                if (size != null) {
                                    totalKnown += size
                                } else {
                                    unknownCount++
                                }
                            }
                            when {
                                totalKnown > 0L && unknownCount > 0 -> "${ByteFormat.format(totalKnown, locale)}+"
                                totalKnown > 0L -> ByteFormat.format(totalKnown, locale)
                                else -> null
                            }
                        }
                        val countLabel = stringResource(
                            R.string.downloads_selected_count,
                            LocaleNumbers.integer(locale).format(selectedIds.size.toLong())
                        )
                        Text(
                            text = if (selectedSizeSummary != null) "$countLabel • $selectedSizeSummary" else countLabel,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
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
            // Minimalist Header: Title + Count + Expandable Search + Unified Add (+) + Clean Overflow Menu
            val isSearchVisible = all.isNotEmpty() && (searchExpanded || searchQuery.isNotEmpty())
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
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (all.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                if (isSearchVisible) {
                                    viewModel.setDownloadsSearchQuery("")
                                    searchExpanded = false
                                } else {
                                    searchExpanded = true
                                }
                            },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = if (isSearchVisible) Icons.Default.Close else Icons.Default.Search,
                                contentDescription = stringResource(R.string.action_search),
                                tint = if (isSearchVisible) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Surface(
                        onClick = { onOpenAddDialog("") },
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = stringResource(R.string.action_add),
                                modifier = Modifier.size(19.dp)
                            )
                        }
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

            // Expandable Search Field
            AnimatedVisibility(
                visible = isSearchVisible,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Surface(
                    shape = RoundedCornerShape(13.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(
                        1.dp,
                        if (searchQuery.isNotEmpty()) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp)
                        .height(38.dp)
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
                            modifier = Modifier.size(17.dp)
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(searchFocusRequester)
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
            }

            // Compact Filter Capsule + Inline Active-Filter Chips
            if (all.isNotEmpty()) {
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

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        onClick = { showFilterSheet = true },
                        shape = RoundedCornerShape(9.dp),
                        color = if (hasActiveFilters) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        border = BorderStroke(
                            1.dp,
                            if (hasActiveFilters) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                        ),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            FilterSlidersGlyph(
                                color = if (hasActiveFilters) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                size = 14.dp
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
                                        .size(17.dp)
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
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }

                    if (selectedTab != DownloadsTab.ALL) {
                        FilterChip(
                            selected = true,
                            onClick = { viewModel.selectDownloadsTab(DownloadsTab.ALL) },
                            shape = RoundedCornerShape(11.dp),
                            modifier = Modifier.height(32.dp),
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
                            modifier = Modifier.height(32.dp),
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
                            modifier = Modifier.height(32.dp),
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
                    shape = RoundedCornerShape(11.dp),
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
                val cardScheduleStart = formatScheduleClock(
                    settings.smartScheduleStartHour,
                    settings.smartScheduleStartMinute,
                    locale
                )

                @Composable
                fun renderDownloadCard(item: DownloadEntity) {
                    val isItemSelected = item.id in selectedIds
                    HomeLiveDownloadCard(
                        item = item,
                        torrentTask = torrentTasks[item.id],
                        viewModel = viewModel,
                        scheduleStartLabel = cardScheduleStart,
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
                            val targetPage = item.originPageUrl?.takeIf { it.isNotBlank() } ?: item.url
                            viewModel.requestOpenInBrowser(targetPage, refreshDownloadId = item.id)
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
                                        val chooser = Intent.createChooser(shareIntent, item.fileName)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        context.startActivity(chooser)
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

                if (groupingEnabled) {
                    displayEntries.forEach { entry ->
                        when (entry) {
                            is DownloadDisplayEntry.Single -> {
                                item(key = entry.item.id) {
                                    renderDownloadCard(entry.item)
                                }
                            }
                            is DownloadDisplayEntry.Group -> {
                                val isGroupExpanded = entry.key in expandedGroupKeys
                                item(key = "grp_${entry.key}") {
                                    val groupIds = remember(entry.items) { entry.items.map { it.id } }
                                    val selectedInGroup = remember(groupIds, selectedIds) {
                                        groupIds.count { it in selectedIds }
                                    }
                                    RelatedDownloadGroupHeader(
                                        group = entry,
                                        expanded = isGroupExpanded,
                                        selectionMode = selectionMode,
                                        allSelected = selectedInGroup == groupIds.size && groupIds.isNotEmpty(),
                                        partiallySelected = selectedInGroup in 1 until groupIds.size,
                                        locale = locale,
                                        onToggleExpand = {
                                            expandedGroupKeys = if (isGroupExpanded) {
                                                expandedGroupKeys - entry.key
                                            } else {
                                                expandedGroupKeys + entry.key
                                            }
                                        },
                                        onToggleSelectGroup = {
                                            if (selectedInGroup == groupIds.size) {
                                                selectedIds = selectedIds - groupIds.toSet()
                                                if (lastSelectionAnchorId in groupIds) {
                                                    lastSelectionAnchorId = selectedIds.lastOrNull()
                                                }
                                            } else {
                                                selectedIds = selectedIds + groupIds
                                                lastSelectionAnchorId = groupIds.lastOrNull()
                                            }
                                        }
                                    )
                                }
                                if (isGroupExpanded) {
                                    items(entry.items, key = { it.id }) { child ->
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 10.dp)
                                        ) {
                                            renderDownloadCard(child)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    items(displayed, key = { it.id }) { item ->
                        if (selectedTab == DownloadsTab.RECOVERY) {
                            RecoveryItemCard(
                                item = item,
                                onResume = { viewModel.resume(item.id) },
                                onRevalidate = { viewModel.revalidate(item.id) },
                                onRestart = { viewModel.restart(item.id) },
                                onDiscard = { viewModel.cancel(item.id) },
                                onRefreshInBrowser = {
                                    val targetPage = item.originPageUrl?.takeIf { it.isNotBlank() } ?: item.url
                                    viewModel.requestOpenInBrowser(targetPage, refreshDownloadId = item.id)
                                    onNavigateToBrowser()
                                }
                            )
                        } else {
                            renderDownloadCard(item)
                        }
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
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (reorderableSelectedIds.isNotEmpty() && hasMultipleQueueable) {
                            FilledTonalIconButton(
                                onClick = {
                                    lastReorderMoveUp = true
                                    lastReorderAtMs = System.currentTimeMillis()
                                    viewModel.moveDownloadsToQueueEdge(reorderableSelectedIds, toFirst = true)
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                MoveQueueEdgeGlyph(
                                    toFirst = true,
                                    color = MaterialTheme.colorScheme.primary,
                                    size = 18.dp
                                )
                            }
                            FilledTonalIconButton(
                                onClick = {
                                    lastReorderMoveUp = true
                                    lastReorderAtMs = System.currentTimeMillis()
                                    viewModel.moveDownloadsInQueue(reorderableSelectedIds, moveUp = true)
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowUp,
                                    contentDescription = stringResource(R.string.action_move_up),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                            FilledTonalIconButton(
                                onClick = {
                                    lastReorderMoveUp = false
                                    lastReorderAtMs = System.currentTimeMillis()
                                    viewModel.moveDownloadsInQueue(reorderableSelectedIds, moveUp = false)
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = stringResource(R.string.action_move_down),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                            FilledTonalIconButton(
                                onClick = {
                                    lastReorderMoveUp = false
                                    lastReorderAtMs = System.currentTimeMillis()
                                    viewModel.moveDownloadsToQueueEdge(reorderableSelectedIds, toFirst = false)
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                MoveQueueEdgeGlyph(
                                    toFirst = false,
                                    color = MaterialTheme.colorScheme.primary,
                                    size = 18.dp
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
    size: Dp = 22.dp,
    cutoutColor: Color = MaterialTheme.colorScheme.surface
) {
    Canvas(modifier = Modifier.size(size)) {
        val s = minOf(this.size.width, this.size.height) / 48f
        val ox = (this.size.width - 48f * s) / 2f
        val oy = (this.size.height - 48f * s) / 2f
        fun x(v: Float) = ox + v * s
        fun y(v: Float) = oy + v * s
        fun stroke(w: Float) = Stroke(width = w * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

        fun docOutlinePath(foldX: Float, foldY: Float): Path = Path().apply {
            val r = 2.5f
            moveTo(x(10f), y(4f + r))
            quadraticTo(x(10f), y(4f), x(10f + r), y(4f))
            lineTo(x(foldX), y(4f))
            lineTo(x(38f), y(foldY))
            lineTo(x(38f), y(44f - r))
            quadraticTo(x(38f), y(44f), x(38f - r), y(44f))
            lineTo(x(10f + r), y(44f))
            quadraticTo(x(10f), y(44f), x(10f), y(44f - r))
            close()
        }

        fun docFoldPath(foldX: Float, foldY: Float): Path = Path().apply {
            val r = 1.8f
            moveTo(x(foldX), y(4f))
            lineTo(x(foldX), y(foldY - r))
            quadraticTo(x(foldX), y(foldY), x(foldX + r), y(foldY))
            lineTo(x(38f), y(foldY))
            close()
        }

        when (kind) {
            FileGlyphKind.ARCHIVE -> {
                // Style 2: Folded Archive Page + Zipper Track + Solid ZIP Ribbon
                val body = docOutlinePath(29.2f, 12.8f)
                val fold = docFoldPath(29.0f, 13.0f)
                drawPath(body, color = tint.copy(alpha = 0.16f))
                drawPath(body, color = tint, style = stroke(2.4f))
                drawPath(fold, color = tint.copy(alpha = 0.45f))
                drawPath(fold, color = tint, style = stroke(2.1f))

                // Upper zipper track & alternating teeth
                drawRect(
                    color = tint.copy(alpha = 0.16f),
                    topLeft = Offset(x(18.2f), y(5.2f)),
                    size = Size(5.6f * s, 19.5f * s)
                )
                val toothCr = CornerRadius(0.8f * s, 0.8f * s)
                drawRoundRect(tint, Offset(x(17.8f), y(7.4f)), Size(3.3f * s, 2.0f * s), toothCr)
                drawRoundRect(tint, Offset(x(21.1f), y(10.2f)), Size(3.3f * s, 2.0f * s), toothCr)
                drawRoundRect(tint, Offset(x(17.8f), y(13.0f)), Size(3.3f * s, 2.0f * s), toothCr)
                drawRoundRect(tint, Offset(x(21.1f), y(15.8f)), Size(3.3f * s, 2.0f * s), toothCr)

                // Slider head + cutout hole
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(x(18.1f), y(18.8f)),
                    size = Size(5.8f * s, 4.8f * s),
                    cornerRadius = CornerRadius(1.6f * s, 1.6f * s)
                )
                drawCircle(color = cutoutColor, radius = 1.05f * s, center = Offset(x(21.0f), y(21.2f)))

                // Solid ZIP ribbon band
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(x(6.5f), y(27.2f)),
                    size = Size(35.0f * s, 12.2f * s),
                    cornerRadius = CornerRadius(3.4f * s, 3.4f * s)
                )
                // Crisp vector letters: Z I P
                val letterZ = Path().apply {
                    moveTo(x(13.5f), y(30.2f))
                    lineTo(x(19.0f), y(30.2f))
                    lineTo(x(13.5f), y(36.4f))
                    lineTo(x(19.0f), y(36.4f))
                }
                drawPath(letterZ, color = cutoutColor, style = stroke(2.15f))
                drawLine(
                    color = cutoutColor,
                    start = Offset(x(23.5f), y(30.2f)),
                    end = Offset(x(23.5f), y(36.4f)),
                    strokeWidth = 2.2f * s,
                    cap = StrokeCap.Round
                )
                val letterP = Path().apply {
                    moveTo(x(28.2f), y(36.4f))
                    lineTo(x(28.2f), y(30.2f))
                    lineTo(x(31.8f), y(30.2f))
                    cubicTo(x(33.1f), y(30.2f), x(34.0f), y(31.0f), x(34.0f), y(32.15f))
                    cubicTo(x(34.0f), y(33.3f), x(33.1f), y(34.1f), x(31.8f), y(34.1f))
                    lineTo(x(28.2f), y(34.1f))
                }
                drawPath(letterP, color = cutoutColor, style = stroke(2.15f))
            }

            FileGlyphKind.VIDEO -> {
                // Cinema Filmstrip + Play Stage
                val frameCr = CornerRadius(5.5f * s, 5.5f * s)
                drawRoundRect(tint.copy(alpha = 0.16f), Offset(x(4.5f), y(8f)), Size(39f * s, 32f * s), frameCr)
                drawRoundRect(tint, Offset(x(4.5f), y(8f)), Size(39f * s, 32f * s), frameCr, style = stroke(2.4f))

                val railColor = tint.copy(alpha = 0.7f)
                drawLine(railColor, Offset(x(13f), y(8f)), Offset(x(13f), y(40f)), strokeWidth = 2.0f * s)
                drawLine(railColor, Offset(x(35f), y(8f)), Offset(x(35f), y(40f)), strokeWidth = 2.0f * s)

                val holeCr = CornerRadius(1.0f * s, 1.0f * s)
                val holeYs = floatArrayOf(11.6f, 18.6f, 25.6f, 32.6f)
                for (hy in holeYs) {
                    drawRoundRect(tint, Offset(x(7.4f), y(hy)), Size(3.0f * s, 4.0f * s), holeCr)
                    drawRoundRect(tint, Offset(x(37.6f), y(hy)), Size(3.0f * s, 4.0f * s), holeCr)
                }

                drawCircle(tint.copy(alpha = 0.22f), radius = 8.2f * s, center = Offset(x(24f), y(24f)))
                val playTri = Path().apply {
                    moveTo(x(21.4f), y(19.0f))
                    lineTo(x(29.8f), y(24.0f))
                    lineTo(x(21.4f), y(29.0f))
                    close()
                }
                drawPath(playTri, color = tint)
            }

            FileGlyphKind.AUDIO -> {
                // Vinyl Disc + Double-Beamed Musical Note
                val center = Offset(x(24f), y(24f))
                drawCircle(tint.copy(alpha = 0.14f), radius = 19f * s, center = center)
                drawCircle(tint, radius = 19f * s, center = center, style = stroke(2.2f))
                drawCircle(
                    color = tint.copy(alpha = 0.28f),
                    radius = 14.2f * s,
                    center = center,
                    style = Stroke(
                        width = 1.3f * s,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f * s, 8f * s), 0f)
                    )
                )

                val stems = Path().apply {
                    moveTo(x(19.5f), y(30.2f))
                    lineTo(x(19.5f), y(14.4f))
                    lineTo(x(33.5f), y(11.4f))
                    lineTo(x(33.5f), y(27.2f))
                }
                drawPath(stems, color = tint, style = stroke(2.7f))

                val topBeam = Path().apply {
                    moveTo(x(19.5f), y(14.4f))
                    lineTo(x(33.5f), y(11.4f))
                    lineTo(x(33.5f), y(15.4f))
                    lineTo(x(19.5f), y(18.4f))
                    close()
                }
                drawPath(topBeam, color = tint)
                drawLine(
                    color = tint.copy(alpha = 0.65f),
                    start = Offset(x(19.5f), y(20.6f)),
                    end = Offset(x(33.5f), y(17.6f)),
                    strokeWidth = 2.0f * s,
                    cap = StrokeCap.Round
                )

                rotate(-16f, pivot = Offset(x(16.2f), y(31.2f))) {
                    drawOval(
                        color = tint,
                        topLeft = Offset(x(16.2f - 4.5f), y(31.2f - 3.5f)),
                        size = Size(9.0f * s, 7.0f * s)
                    )
                }
                rotate(-16f, pivot = Offset(x(30.2f), y(28.2f))) {
                    drawOval(
                        color = tint,
                        topLeft = Offset(x(30.2f - 4.5f), y(28.2f - 3.5f)),
                        size = Size(9.0f * s, 7.0f * s)
                    )
                }
            }

            FileGlyphKind.APK -> {
                // Android Installer + Install Chevron
                drawLine(tint, Offset(x(17.8f), y(12.2f)), Offset(x(14.2f), y(6.6f)), strokeWidth = 2.6f * s, cap = StrokeCap.Round)
                drawLine(tint, Offset(x(30.2f), y(12.2f)), Offset(x(33.8f), y(6.6f)), strokeWidth = 2.6f * s, cap = StrokeCap.Round)

                val head = Path().apply {
                    moveTo(x(12.2f), y(22.8f))
                    cubicTo(x(12.2f), y(15.6f), x(17.4f), y(10.6f), x(24.0f), y(10.6f))
                    cubicTo(x(30.6f), y(10.6f), x(35.8f), y(15.6f), x(35.8f), y(22.8f))
                    close()
                }
                drawPath(head, color = tint)
                drawCircle(cutoutColor, radius = 1.75f * s, center = Offset(x(18.8f), y(17.3f)))
                drawCircle(cutoutColor, radius = 1.75f * s, center = Offset(x(29.2f), y(17.3f)))

                val armCr = CornerRadius(2.1f * s, 2.1f * s)
                drawRoundRect(tint.copy(alpha = 0.65f), Offset(x(6.0f), y(25.2f)), Size(4.2f * s, 12.0f * s), armCr)
                drawRoundRect(tint.copy(alpha = 0.65f), Offset(x(37.8f), y(25.2f)), Size(4.2f * s, 12.0f * s), armCr)

                val torso = Path().apply {
                    moveTo(x(12.2f), y(25.0f))
                    lineTo(x(35.8f), y(25.0f))
                    lineTo(x(35.8f), y(36.8f))
                    quadraticTo(x(35.8f), y(41.0f), x(31.5f), y(41.0f))
                    lineTo(x(16.5f), y(41.0f))
                    quadraticTo(x(12.2f), y(41.0f), x(12.2f), y(36.8f))
                    close()
                }
                drawPath(torso, color = tint.copy(alpha = 0.22f))
                drawPath(torso, color = tint, style = stroke(2.3f))

                drawLine(tint, Offset(x(24f), y(28.3f)), Offset(x(24f), y(36.2f)), strokeWidth = 2.5f * s, cap = StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(x(19.8f), y(33.0f))
                    lineTo(x(24.0f), y(37.2f))
                    lineTo(x(28.2f), y(33.0f))
                }
                drawPath(arrow, color = tint, style = stroke(2.5f))
            }

            FileGlyphKind.DOCUMENT -> {
                // Folded Document + Header Accent + Structured Text Lines
                val body = docOutlinePath(28.8f, 13.2f)
                val fold = docFoldPath(28.6f, 13.4f)
                drawPath(body, color = tint.copy(alpha = 0.15f))
                drawPath(body, color = tint, style = stroke(2.4f))
                drawPath(fold, color = tint.copy(alpha = 0.45f))
                drawPath(fold, color = tint, style = stroke(2.1f))

                drawRoundRect(tint, Offset(x(14.5f), y(11.2f)), Size(9.5f * s, 4.2f * s), CornerRadius(1.6f * s, 1.6f * s))
                val lineCr = CornerRadius(1.3f * s, 1.3f * s)
                drawRoundRect(tint, Offset(x(14.5f), y(19.2f)), Size(19.0f * s, 2.6f * s), lineCr)
                drawRoundRect(tint.copy(alpha = 0.72f), Offset(x(14.5f), y(24.6f)), Size(19.0f * s, 2.6f * s), lineCr)
                drawRoundRect(tint.copy(alpha = 0.72f), Offset(x(14.5f), y(30.0f)), Size(19.0f * s, 2.6f * s), lineCr)
                drawRoundRect(tint.copy(alpha = 0.50f), Offset(x(14.5f), y(35.4f)), Size(12.2f * s, 2.6f * s), lineCr)
            }

            FileGlyphKind.IMAGE -> {
                // Stacked Photo Frame + Sun + Overlapping Peaks
                val rearFrame = Path().apply {
                    moveTo(x(13f), y(10.5f))
                    lineTo(x(13f), y(8.5f))
                    quadraticTo(x(13f), y(5.5f), x(16f), y(5.5f))
                    lineTo(x(38.5f), y(5.5f))
                    quadraticTo(x(41.5f), y(5.5f), x(41.5f), y(8.5f))
                    lineTo(x(41.5f), y(31f))
                    quadraticTo(x(41.5f), y(34f), x(38.5f), y(34f))
                    lineTo(x(36.5f), y(34f))
                }
                drawPath(rearFrame, color = tint.copy(alpha = 0.10f))
                drawPath(rearFrame, color = tint.copy(alpha = 0.55f), style = stroke(2.1f))

                val frameCr = CornerRadius(4.8f * s, 4.8f * s)
                val frameRect = Rect(x(6.5f), y(11.5f), x(37.0f), y(42.0f))
                val frameClip = Path().apply {
                    addRoundRect(RoundRect(frameRect, frameCr))
                }

                clipPath(frameClip) {
                    drawRect(tint.copy(alpha = 0.15f), topLeft = frameRect.topLeft, size = frameRect.size)
                    drawCircle(tint, radius = 3.2f * s, center = Offset(x(14.8f), y(19.6f)))

                    val backPeak = Path().apply {
                        moveTo(x(21.0f), y(38.2f))
                        lineTo(x(29.75f), y(26.2f))
                        lineTo(x(37.0f), y(35.5f))
                        lineTo(x(37.0f), y(42.0f))
                        lineTo(x(21.0f), y(42.0f))
                        close()
                    }
                    drawPath(backPeak, color = tint.copy(alpha = 0.48f))

                    val frontPeak = Path().apply {
                        moveTo(x(6.5f), y(41.2f))
                        lineTo(x(18.85f), y(25.0f))
                        lineTo(x(30.4f), y(42.0f))
                        lineTo(x(6.5f), y(42.0f))
                        close()
                    }
                    drawPath(frontPeak, color = tint)

                    val snowCap = Path().apply {
                        moveTo(x(16.2f), y(28.0f))
                        lineTo(x(18.85f), y(25.4f))
                        lineTo(x(21.5f), y(28.0f))
                        lineTo(x(19.8f), y(29.1f))
                        lineTo(x(18.85f), y(28.1f))
                        lineTo(x(17.9f), y(29.1f))
                        close()
                    }
                    drawPath(snowCap, color = cutoutColor.copy(alpha = 0.85f))
                }
                drawRoundRect(tint, frameRect.topLeft, frameRect.size, frameCr, style = stroke(2.4f))
            }

            FileGlyphKind.TORRENT -> {
                // P2P Magnet + Wave Arcs
                val outerWave = Path().apply {
                    moveTo(x(18.6f), y(9.8f))
                    cubicTo(x(20.2f), y(7.8f), x(22.0f), y(7.0f), x(24.0f), y(7.0f))
                    cubicTo(x(26.0f), y(7.0f), x(27.8f), y(7.8f), x(29.4f), y(9.8f))
                }
                drawPath(outerWave, color = tint.copy(alpha = 0.55f), style = stroke(2.2f))

                val innerWave = Path().apply {
                    moveTo(x(21.2f), y(13.0f))
                    cubicTo(x(22.0f), y(12.1f), x(23.0f), y(11.7f), x(24.0f), y(11.7f))
                    cubicTo(x(25.0f), y(11.7f), x(26.0f), y(12.1f), x(26.8f), y(13.0f))
                }
                drawPath(innerWave, color = tint, style = stroke(2.2f))

                val magnetBody = Path().apply {
                    moveTo(x(9.5f), y(16.5f))
                    lineTo(x(9.5f), y(27.5f))
                    arcTo(
                        rect = Rect(x(9.5f), y(13.0f), x(38.5f), y(42.0f)),
                        startAngleDegrees = 180f,
                        sweepAngleDegrees = -180f,
                        forceMoveTo = false
                    )
                    lineTo(x(38.5f), y(16.5f))
                    lineTo(x(30.0f), y(16.5f))
                    lineTo(x(30.0f), y(27.5f))
                    arcTo(
                        rect = Rect(x(18.0f), y(21.5f), x(30.0f), y(33.5f)),
                        startAngleDegrees = 0f,
                        sweepAngleDegrees = 180f,
                        forceMoveTo = false
                    )
                    lineTo(x(18.0f), y(16.5f))
                    close()
                }
                drawPath(magnetBody, color = tint.copy(alpha = 0.22f))
                drawPath(magnetBody, color = tint, style = stroke(2.4f))

                val poleCr = CornerRadius(2.0f * s, 2.0f * s)
                drawRoundRect(tint, Offset(x(9.5f), y(13.5f)), Size(8.5f * s, 7.5f * s), poleCr)
                drawRoundRect(tint, Offset(x(30.0f), y(13.5f)), Size(8.5f * s, 7.5f * s), poleCr)

                drawLine(cutoutColor, Offset(x(11.8f), y(17.2f)), Offset(x(15.7f), y(17.2f)), strokeWidth = 1.9f * s, cap = StrokeCap.Round)
                drawLine(cutoutColor, Offset(x(32.3f), y(17.2f)), Offset(x(36.2f), y(17.2f)), strokeWidth = 1.9f * s, cap = StrokeCap.Round)

                drawArc(
                    color = tint.copy(alpha = 0.65f),
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(x(13.8f), y(17.6f)),
                    size = Size(20.4f * s, 20.4f * s),
                    style = stroke(2.2f)
                )
            }

            FileGlyphKind.OTHER -> {
                // Folded File + Optical Data Disc
                val body = docOutlinePath(28.8f, 13.2f)
                val fold = docFoldPath(28.6f, 13.4f)
                drawPath(body, color = tint.copy(alpha = 0.15f))
                drawPath(body, color = tint, style = stroke(2.4f))
                drawPath(fold, color = tint.copy(alpha = 0.45f))
                drawPath(fold, color = tint, style = stroke(2.1f))

                val discCenter = Offset(x(24f), y(27.5f))
                drawCircle(tint.copy(alpha = 0.22f), radius = 8.8f * s, center = discCenter)
                drawCircle(tint, radius = 8.8f * s, center = discCenter, style = stroke(2.2f))
                drawCircle(cutoutColor, radius = 3.0f * s, center = discCenter)
                drawCircle(tint, radius = 3.0f * s, center = discCenter, style = stroke(2.0f))

                val spokeColor = tint.copy(alpha = 0.65f)
                drawLine(spokeColor, Offset(x(24f), y(18.7f)), Offset(x(24f), y(22.0f)), strokeWidth = 2.0f * s, cap = StrokeCap.Round)
                drawLine(spokeColor, Offset(x(31.5f), y(31.8f)), Offset(x(28.8f), y(30.2f)), strokeWidth = 2.0f * s, cap = StrokeCap.Round)

                drawCircle(tint, radius = 1.5f * s, center = Offset(x(15.5f), y(12.5f)))
                drawCircle(tint.copy(alpha = 0.55f), radius = 1.5f * s, center = Offset(x(20.2f), y(12.5f)))
            }
        }
    }
}
@Composable
private fun PauseGlyph(color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val barWidth = w * 0.21f
        val barHeight = h * 0.64f
        val top = (h - barHeight) / 2f
        val cr = CornerRadius(1.8.dp.toPx(), 1.8.dp.toPx())
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.21f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = cr
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.58f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = cr
        )
    }
}

@Composable
private fun PlayGlyph(color: Color, size: Dp = 16.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.28f, h * 0.19f)
            lineTo(w * 0.80f, h * 0.50f)
            lineTo(w * 0.28f, h * 0.81f)
            close()
        }
        drawPath(path = path, color = color)
    }
}
@Composable
private fun RetryGlyph(color: Color, size: Dp = 16.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = 1.75.dp.toPx()
        val inset = w * 0.18f
        drawArc(
            color = color,
            startAngle = 35f,
            sweepAngle = 290f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(w - inset * 2f, h - inset * 2f),
            style = Stroke(width = sw, cap = StrokeCap.Round)
        )
        val head = Path().apply {
            moveTo(w * 0.79f, h * 0.13f)
            lineTo(w * 0.77f, h * 0.32f)
            lineTo(w * 0.58f, h * 0.30f)
        }
        drawPath(
            path = head,
            color = color,
            style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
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

@Composable
private fun MoveQueueEdgeGlyph(
    toFirst: Boolean,
    color: Color,
    size: Dp = 18.dp
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = 1.9.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        if (toFirst) {
            drawLine(color, Offset(w * 0.22f, h * 0.22f), Offset(w * 0.78f, h * 0.22f), strokeWidth = sw, cap = StrokeCap.Round)
            val arrow = Path().apply {
                moveTo(w * 0.28f, h * 0.62f)
                lineTo(w * 0.50f, h * 0.38f)
                lineTo(w * 0.72f, h * 0.62f)
            }
            drawPath(arrow, color = color, style = stroke)
            drawLine(color, Offset(w * 0.50f, h * 0.40f), Offset(w * 0.50f, h * 0.80f), strokeWidth = sw, cap = StrokeCap.Round)
        } else {
            drawLine(color, Offset(w * 0.22f, h * 0.78f), Offset(w * 0.78f, h * 0.78f), strokeWidth = sw, cap = StrokeCap.Round)
            val arrow = Path().apply {
                moveTo(w * 0.28f, h * 0.38f)
                lineTo(w * 0.50f, h * 0.62f)
                lineTo(w * 0.72f, h * 0.38f)
            }
            drawPath(arrow, color = color, style = stroke)
            drawLine(color, Offset(w * 0.50f, h * 0.20f), Offset(w * 0.50f, h * 0.60f), strokeWidth = sw, cap = StrokeCap.Round)
        }
    }
}

private sealed interface DownloadDisplayEntry {
    data class Single(val item: DownloadEntity) : DownloadDisplayEntry
    data class Group(
        val key: String,
        val title: String,
        val items: List<DownloadEntity>
    ) : DownloadDisplayEntry
}

private object RelatedDownloadsGrouper {
    private val multiPartExtRegex = Regex("(?i)(?:\\.part\\d+)?\\.(?:rar|zip|7z|tar|gz|xz|bz2|r\\d{2}|z\\d{2}|\\d{3})$")
    private val genericExtRegex = Regex("\\.[A-Za-z0-9]{1,6}$")
    private val seasonEpisodeRegex = Regex("(?i)\\b(S\\d{1,2})[ ._-]?E\\d{1,3}\\b.*$")
    private val episodeMarkerRegex = Regex("(?i)[ ._-]*(?:episode|episodes|ep|part|pt|disc|cd|track|vol|volume|chapter|ch)[ ._-]*\\d+.*$")
    private val bracketNumberRegex = Regex("[ ._-]*(?:\\(\\d{1,4}\\)|\\[\\d{1,4}\\])+$")
    private val trailingIndexRegex = Regex("[ ._-]+\\d{1,4}$")
    private val separatorRegex = Regex("[._\\-]+")
    private val whitespaceRegex = Regex("\\s+")

    fun group(items: List<DownloadEntity>): List<DownloadDisplayEntry> {
        if (items.size < 2) return items.map { DownloadDisplayEntry.Single(it) }

        val nameKeys = items.map { extractFilenameFamily(it.fileName) }
        val nameCounts = HashMap<String, Int>()
        nameKeys.forEach { family ->
            if (family != null) {
                nameCounts[family.first] = (nameCounts[family.first] ?: 0) + 1
            }
        }

        val originKeys = items.mapIndexed { idx, item ->
            val nameFam = nameKeys[idx]
            if (nameFam != null && (nameCounts[nameFam.first] ?: 0) >= 2) {
                null
            } else {
                extractOriginPageFamily(item.originPageUrl)
            }
        }
        val originCounts = HashMap<String, Int>()
        originKeys.forEach { origin ->
            if (origin != null) {
                originCounts[origin.first] = (originCounts[origin.first] ?: 0) + 1
            }
        }

        val buckets = LinkedHashMap<String, Pair<String, MutableList<DownloadEntity>>>()
        val orderedKeys = ArrayList<String>()

        items.forEachIndexed { idx, item ->
            val nameFam = nameKeys[idx]
            val originFam = originKeys[idx]
            val chosen = when {
                nameFam != null && (nameCounts[nameFam.first] ?: 0) >= 2 -> "n:${nameFam.first}" to nameFam.second
                originFam != null && (originCounts[originFam.first] ?: 0) >= 2 -> "p:${originFam.first}" to originFam.second
                else -> null
            }
            if (chosen != null) {
                val existing = buckets[chosen.first]
                if (existing == null) {
                    buckets[chosen.first] = chosen.second to mutableListOf(item)
                    orderedKeys += chosen.first
                } else {
                    existing.second += item
                }
            } else {
                val singleKey = "s:${item.id}"
                buckets[singleKey] = item.fileName to mutableListOf(item)
                orderedKeys += singleKey
            }
        }

        return orderedKeys.map { key ->
            val (title, groupItems) = buckets.getValue(key)
            if (groupItems.size >= 2) {
                DownloadDisplayEntry.Group(key = key, title = title, items = groupItems)
            } else {
                DownloadDisplayEntry.Single(groupItems.first())
            }
        }
    }

    private fun extractFilenameFamily(fileName: String): Pair<String, String>? {
        var stem = fileName.trim()
        stem = multiPartExtRegex.replace(stem, "")
        stem = genericExtRegex.replace(stem, "")

        var cleaned = seasonEpisodeRegex.replace(stem, " $1")
        cleaned = episodeMarkerRegex.replace(cleaned, "")
        cleaned = bracketNumberRegex.replace(cleaned, "")
        cleaned = trailingIndexRegex.replace(cleaned, "")
        cleaned = separatorRegex.replace(cleaned, " ")
        cleaned = whitespaceRegex.replace(cleaned, " ").trim()

        val letterCount = cleaned.count { it.isLetter() }
        if (cleaned.length < 3 || letterCount < 2) return null

        val normalizedKey = cleaned.lowercase(Locale.ROOT)
        return normalizedKey to cleaned
    }

    private fun extractOriginPageFamily(originPageUrl: String?): Pair<String, String>? {
        val raw = originPageUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: return null
        val path = uri.path?.trimEnd('/').orEmpty()
        if (path.length <= 1) return null
        val lastSeg = path.substringAfterLast('/')
            .replace(Regex("[._\\-]+"), " ")
            .trim()
            .takeIf { it.length >= 3 }
        val title = if (lastSeg != null) "$lastSeg ($host)" else host
        return "$host${path.lowercase(Locale.ROOT)}" to title
    }
}

@Composable
private fun RelatedDownloadGroupHeader(
    group: DownloadDisplayEntry.Group,
    expanded: Boolean,
    selectionMode: Boolean,
    allSelected: Boolean,
    partiallySelected: Boolean,
    locale: Locale,
    onToggleExpand: () -> Unit,
    onToggleSelectGroup: () -> Unit
) {
    val tokens = TylosTheme.tokens
    val isLightTheme = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val cardShape = RoundedCornerShape(tokens.cardCornerRadius)
    val lightShadowTint = Color(0xFF0F172A).copy(alpha = 0.08f)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "groupChevronRotation"
    )

    val completedCount = remember(group.items) {
        group.items.count { it.status == DownloadStatus.COMPLETED }
    }
    val hasActive = remember(group.items) {
        group.items.any {
            it.status == DownloadStatus.ACTIVE ||
                    it.status == DownloadStatus.VERIFYING ||
                    it.status == DownloadStatus.PUBLISHING
        }
    }
    val totalSizeLabel = remember(group.items, locale) {
        var totalKnown = 0L
        var unknown = 0
        for (item in group.items) {
            val bytes = item.totalBytes?.takeIf { it > 0L }
                ?: item.downloadedBytes.takeIf { it > 0L && item.status == DownloadStatus.COMPLETED }
            if (bytes != null) totalKnown += bytes else unknown++
        }
        when {
            totalKnown > 0L && unknown > 0 -> "${ByteFormat.format(totalKnown, locale)}+"
            totalKnown > 0L -> ByteFormat.format(totalKnown, locale)
            else -> null
        }
    }
    val nf = remember(locale) { LocaleNumbers.integer(locale) }
    val accent = if (hasActive) tokens.statusColor(DownloadStatus.ACTIVE) else MaterialTheme.colorScheme.primary

    Surface(
        onClick = { if (selectionMode) onToggleSelectGroup() else onToggleExpand() },
        shape = cardShape,
        color = if (allSelected && selectionMode) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(
            width = if (expanded || (allSelected && selectionMode)) 1.2.dp else 1.dp,
            color = if (expanded || (allSelected && selectionMode)) accent.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isLightTheme) {
                    Modifier.shadow(
                        elevation = 1.5.dp,
                        shape = cardShape,
                        clip = false,
                        ambientColor = lightShadowTint,
                        spotColor = lightShadowTint
                    )
                } else {
                    Modifier
                }
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .drawWithContent {
                    drawContent()
                    val railWidth = 3.5.dp.toPx()
                    val railLeft = if (layoutDirection == LayoutDirection.Rtl) {
                        size.width - railWidth
                    } else {
                        0f
                    }
                    drawRect(
                        color = accent,
                        topLeft = Offset(railLeft, 0f),
                        size = Size(railWidth, size.height)
                    )
                }
                .padding(start = 14.dp, end = 11.dp, top = 10.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectionMode) {
                Box(
                    modifier = Modifier.size(36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    allSelected -> MaterialTheme.colorScheme.primary
                                    partiallySelected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                                    else -> Color.Transparent
                                }
                            )
                            .border(
                                width = 2.dp,
                                color = if (allSelected || partiallySelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                shape = CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (allSelected) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(14.dp)
                            )
                        } else if (partiallySelected) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(accent.copy(alpha = 0.13f))
                        .border(1.dp, accent.copy(alpha = 0.28f), RoundedCornerShape(11.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = nf.format(group.items.size.toLong()),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.ExtraBold,
                        color = accent
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = BidiText.auto(group.title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val metaParts = buildList {
                    add(stringResource(R.string.downloads_group_items_count, nf.format(group.items.size.toLong())))
                    if (totalSizeLabel != null) add(totalSizeLabel)
                    if (completedCount > 0) {
                        add(
                            stringResource(
                                R.string.downloads_group_completed_progress,
                                nf.format(completedCount.toLong()),
                                nf.format(group.items.size.toLong())
                            )
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (hasActive) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(accent)
                        )
                    }
                    Text(
                        text = metaParts.joinToString(" • "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            IconButton(
                onClick = onToggleExpand,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(chevronRotation)
                )
            }
        }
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
                        UdmSwitch(checked = enabled, onCheckedChange = { enabled = it })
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
                UdmSwitch(checked = stopAfterQueue, onCheckedChange = { stopAfterQueue = it })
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
            if (item.errorClass == ErrorClass.AUTH || !item.originPageUrl.isNullOrBlank()) {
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
    scheduleStartLabel: String? = null,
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
    val isLightTheme = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val isScheduledPaused = item.status == DownloadStatus.PAUSED &&
            item.pauseReason == PauseReason.SCHEDULE_WINDOW
    val baseStatusColor = tokens.statusColor(item.status)
    val statusColor = if (isScheduledPaused) {
        tokens.scheduleColor(isLightTheme)
    } else {
        baseStatusColor
    }
    val leadingIconAccent = statusColor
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
    val lightShadowTint = Color(0xFF0F172A).copy(alpha = 0.08f)
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)
    } else {
        MaterialTheme.colorScheme.surface
    }
    val borderColor = when {
        isSelected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        isScheduledPaused -> statusColor.copy(alpha = 0.42f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    }

    Surface(
        shape = cardShape,
        color = containerColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isLightTheme) {
                    Modifier.shadow(
                        elevation = 1.5.dp,
                        shape = cardShape,
                        clip = false,
                        ambientColor = lightShadowTint,
                        spotColor = lightShadowTint
                    )
                } else {
                    Modifier
                }
            )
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
        val railColor = if (isSelected) MaterialTheme.colorScheme.primary else statusColor
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .drawWithContent {
                    drawContent()
                    val railWidth = 3.5.dp.toPx()
                    val railLeft = if (layoutDirection == LayoutDirection.Rtl) {
                        size.width - railWidth
                    } else {
                        0f
                    }
                    drawRect(
                        color = railColor,
                        topLeft = Offset(railLeft, 0f),
                        size = Size(railWidth, size.height)
                    )
                }
                .padding(start = 14.dp, end = 11.dp, top = 10.dp, bottom = 10.dp),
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
                    Box(modifier = Modifier.size(38.dp)) {
                        val tileBgAlpha = if (item.status == DownloadStatus.COMPLETED) 0.11f else 0.13f
                        val tileCutoutColor = leadingIconAccent.copy(alpha = tileBgAlpha).compositeOver(containerColor)
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(12.dp))
                                .background(leadingIconAccent.copy(alpha = tileBgAlpha))
                                .border(
                                    width = 1.dp,
                                    color = leadingIconAccent.copy(
                                        alpha = if (item.status == DownloadStatus.COMPLETED) 0.24f else 0.28f
                                    ),
                                    shape = RoundedCornerShape(12.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            CategoryGlyph(
                                kind = glyphKind,
                                tint = leadingIconAccent,
                                size = 22.dp,
                                cutoutColor = tileCutoutColor
                            )
                        }
                        if (isScheduledPaused) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(statusColor)
                                    .border(1.5.dp, containerColor, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                ScheduleClockGlyph(
                                    color = ThemeTokens.autoOnColor(statusColor),
                                    size = 10.dp
                                )
                            }
                        }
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
                            val sizeText = ByteFormat.format(item.totalBytes ?: effectiveDownloadedBytes, locale)
                            val elapsedMs = when {
                                item.activeDurationMs > 0L -> maxOf(1_000L, item.activeDurationMs)
                                item.startedAt != null && item.finishedAt != null && item.finishedAt > item.startedAt ->
                                    maxOf(1_000L, item.finishedAt - item.startedAt)
                                else -> null
                            }
                            if (elapsedMs != null) {
                                "$sizeText • ${DurationFormat.compact(elapsedMs, locale)}"
                            } else {
                                sizeText
                            }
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

                        if (isScheduledPaused) {
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = statusColor.copy(alpha = 0.13f),
                                border = BorderStroke(1.dp, statusColor.copy(alpha = 0.28f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    ScheduleClockGlyph(
                                        color = statusColor,
                                        size = 11.dp
                                    )
                                    val schedLabel = if (!scheduleStartLabel.isNullOrBlank()) {
                                        "${stringResource(R.string.status_scheduled)} • $scheduleStartLabel"
                                    } else {
                                        stringResource(R.string.status_scheduled)
                                    }
                                    Text(
                                        text = schedLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = statusColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        } else {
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
                                    shape = RoundedCornerShape(9.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    if (glyphKind == FileGlyphKind.AUDIO || glyphKind == FileGlyphKind.VIDEO) {
                                        PlayGlyph(
                                            color = LocalContentColor.current,
                                            size = 12.dp
                                        )
                                        Spacer(Modifier.width(4.dp))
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
                                        shape = RoundedCornerShape(9.dp),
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
                                    Surface(
                                        onClick = onPause,
                                        enabled = !isPausing && !isCancelling,
                                        shape = RoundedCornerShape(9.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            PauseGlyph(color = LocalContentColor.current, size = 14.dp)
                                        }
                                    }
                                }
                            }

                            DownloadStatus.QUEUED, DownloadStatus.PAUSED -> {
                                Surface(
                                    onClick = onResume,
                                    shape = RoundedCornerShape(9.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        PlayGlyph(
                                            color = LocalContentColor.current,
                                            size = 14.dp
                                        )
                                    }
                                }
                            }

                            DownloadStatus.FAILED -> {
                                Surface(
                                    onClick = onRetry,
                                    shape = RoundedCornerShape(9.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        RetryGlyph(
                                            color = LocalContentColor.current,
                                            size = 15.dp
                                        )
                                    }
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
                        segmentCount = visualSegments,
                        isActive = item.status == DownloadStatus.ACTIVE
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
            if (item.status == DownloadStatus.FAILED && (!item.errorCode.isNullOrBlank() || !item.originPageUrl.isNullOrBlank())) {
                val canOneTapRevive = !selectionMode && (
                        !item.originPageUrl.isNullOrBlank() ||
                                item.errorClass == ErrorClass.AUTH ||
                                item.errorCode in setOf("http_401", "http_403", "http_404", "http_410")
                        )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!item.errorCode.isNullOrBlank()) {
                        Text(
                            text = "Error: ${BidiText.ltr(item.errorCode)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (canOneTapRevive) {
                        Surface(
                            onClick = onRefreshInBrowser,
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.32f))
                        ) {
                            Text(
                                text = stringResource(R.string.action_refresh_url),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
            val pauseNoteRes = if (item.status == DownloadStatus.PAUSED) {
                when (item.pauseReason) {
                    PauseReason.QUOTA_EXCEEDED -> R.string.pause_reason_quota_exceeded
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
@Composable
private fun CompactDialogField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String = "",
    modifier: Modifier = Modifier,
    ltr: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    isPassword: Boolean = false,
    onClear: (() -> Unit)? = null
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        val fieldContent: @Composable () -> Unit = {
            Surface(
                shape = RoundedCornerShape(11.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    1.dp,
                    if (value.isNotEmpty()) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) {
                            Text(
                                text = placeholder,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = value,
                            onValueChange = onValueChange,
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                            visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (value.isNotEmpty() && onClear != null) {
                        IconButton(
                            onClick = onClear,
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.action_clear),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
        if (ltr) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                fieldContent()
            }
        } else {
            fieldContent()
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
    initialOriginPageUrl: String? = null,
    showModeTabs: Boolean = false,
    onPickTorrentFile: ((Uri) -> Unit)? = null,
    viewModel: TylosViewModel,
    onOpenMagnet: (String) -> Unit = {},
    onStartRequested: (() -> Unit)? = null,
    onEnqueued: (() -> Unit)? = null,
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

    var isBulkTab by rememberSaveable { mutableStateOf(false) }
    var url by rememberSaveable { mutableStateOf(initialUrl) }
    var fileName by rememberSaveable { mutableStateOf(sanitizedInitialName) }
    var userEditedFileName by rememberSaveable { mutableStateOf(sanitizedInitialName.isNotBlank()) }
    var connections by rememberSaveable {
        mutableIntStateOf(settings.defaultConnectionsPerDownload.coerceIn(0, maxConnections))
    }
    var expectedSha256 by rememberSaveable { mutableStateOf("") }
    var proxyModeName by rememberSaveable { mutableStateOf(PerLinkProxyMode.DEFAULT.name) }
    var customProxyHost by rememberSaveable { mutableStateOf("") }
    var customProxyPort by rememberSaveable { mutableStateOf("") }
    var customProxyUsername by rememberSaveable { mutableStateOf("") }
    var customProxyPassword by remember { mutableStateOf("") }
    var allowHttp by rememberSaveable { mutableStateOf(settings.allowInsecureHttp) }
    var attachCookies by rememberSaveable { mutableStateOf(!initialCookie.isNullOrBlank()) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var duplicateCount by remember { mutableIntStateOf(0) }

    val torrentFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onPickTorrentFile?.invoke(uri)
            onDismiss()
        }
    }
    val selectedProxyMode = PerLinkProxyMode.fromRaw(proxyModeName)
    val isCustomProxySelected = selectedProxyMode == PerLinkProxyMode.HTTP || selectedProxyMode == PerLinkProxyMode.SOCKS5
    val isCustomProxyValid = !isCustomProxySelected || NativeProxyController.isValidHostAndPort(
        customProxyHost,
        customProxyPort.toIntOrNull() ?: 0
    )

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
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        if (showModeTabs && isBulkTab) R.string.action_bulk_add else R.string.add_download_title
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold
                )
                if (!(showModeTabs && isBulkTab) && url.isBlank()) {
                    FilledTonalButton(
                        onClick = {
                            val pasted = viewModel.readClipboardUrlOnUserTap()
                            if (!pasted.isNullOrBlank()) {
                                url = pasted
                            } else {
                                viewModel.showBanner(clipboardEmptyMsg)
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        ClipboardPasteGlyph(
                            color = MaterialTheme.colorScheme.primary,
                            size = 13.dp
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.action_paste),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                } else {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.common_close),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (showModeTabs) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            false to R.string.add_mode_single,
                            true to R.string.action_bulk_add
                        ).forEach { (bulkOption, labelRes) ->
                            val selected = isBulkTab == bulkOption
                            Surface(
                                onClick = { isBulkTab = bulkOption },
                                shape = RoundedCornerShape(9.dp),
                                color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 7.dp, horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(labelRes),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showModeTabs && isBulkTab) {
                AddSheetBulkContent(
                    viewModel = viewModel,
                    onDismiss = onDismiss
                )
            } else {
                CompactDialogField(
                value = url,
                onValueChange = { url = it },
                label = stringResource(R.string.label_url),
                placeholder = stringResource(R.string.hint_enter_url),
                ltr = true,
                onClear = { url = "" }
            )

            CompactDialogField(
                value = fileName,
                onValueChange = {
                    fileName = it
                    userEditedFileName = it.isNotBlank()
                },
                label = stringResource(R.string.label_file_name),
                onClear = {
                    fileName = ""
                    userEditedFileName = false
                }
            )

            if (duplicateCount > 0) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.warning_duplicate_url),
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            if (isHttp) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.warning_insecure_http),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f)
                        )
                        UdmSwitch(checked = allowHttp, onCheckedChange = { allowHttp = it })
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
                        UdmSwitch(checked = attachCookies, onCheckedChange = { attachCookies = it })
                    }
                }
            if (initialIsPrivate) {
                Text(
                    text = stringResource(R.string.warning_private_download_disk),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }

            if (!isMagnet) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.32f),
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
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Settings,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(R.string.add_advanced_options),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                val connSummary = if (connections == 0) {
                                    stringResource(R.string.connections_auto)
                                } else {
                                    LocaleNumbers.integer(locale).format(connections.toLong())
                                }
                                Text(
                                    text = connSummary,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(18.dp)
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
                                    .padding(horizontal = 12.dp)
                                    .padding(bottom = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                )

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = stringResource(R.string.label_connections),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Medium
                                    )
                                    val connOptions = remember { listOf(0, 2, 4, 8, 16) }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        connOptions.forEach { count ->
                                            FilterChip(
                                                selected = connections == count,
                                                onClick = { connections = count },
                                                shape = RoundedCornerShape(10.dp),
                                                label = {
                                                    Text(
                                                        text = if (count == 0) stringResource(R.string.connections_auto)
                                                        else LocaleNumbers.integer(locale).format(count.toLong()),
                                                        style = MaterialTheme.typography.labelSmall
                                                    )
                                                }
                                            )
                                        }
                                    }
                                }

                                CompactDialogField(
                                    value = expectedSha256,
                                    onValueChange = { expectedSha256 = it },
                                    label = stringResource(R.string.label_expected_sha256),
                                    ltr = true,
                                    onClear = { expectedSha256 = "" }
                                )

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = stringResource(R.string.add_proxy_title),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Medium
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        FilterChip(
                                            selected = selectedProxyMode == PerLinkProxyMode.DEFAULT,
                                            onClick = { proxyModeName = PerLinkProxyMode.DEFAULT.name },
                                            shape = RoundedCornerShape(10.dp),
                                            label = { Text(stringResource(R.string.add_proxy_default), style = MaterialTheme.typography.labelSmall) }
                                        )
                                        FilterChip(
                                            selected = selectedProxyMode == PerLinkProxyMode.DIRECT,
                                            onClick = { proxyModeName = PerLinkProxyMode.DIRECT.name },
                                            shape = RoundedCornerShape(10.dp),
                                            label = { Text(stringResource(R.string.add_proxy_direct), style = MaterialTheme.typography.labelSmall) }
                                        )
                                        FilterChip(
                                            selected = isCustomProxySelected,
                                            onClick = {
                                                if (!isCustomProxySelected) {
                                                    proxyModeName = PerLinkProxyMode.HTTP.name
                                                }
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            label = { Text(stringResource(R.string.add_proxy_custom), style = MaterialTheme.typography.labelSmall) }
                                        )
                                    }

                                    if (isCustomProxySelected) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            FilterChip(
                                                selected = selectedProxyMode == PerLinkProxyMode.HTTP,
                                                onClick = { proxyModeName = PerLinkProxyMode.HTTP.name },
                                                shape = RoundedCornerShape(10.dp),
                                                label = { Text(stringResource(R.string.proxy_http), style = MaterialTheme.typography.labelSmall) }
                                            )
                                            FilterChip(
                                                selected = selectedProxyMode == PerLinkProxyMode.SOCKS5,
                                                onClick = { proxyModeName = PerLinkProxyMode.SOCKS5.name },
                                                shape = RoundedCornerShape(10.dp),
                                                label = { Text(stringResource(R.string.proxy_socks5), style = MaterialTheme.typography.labelSmall) }
                                            )
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            CompactDialogField(
                                                value = customProxyHost,
                                                onValueChange = { incoming ->
                                                    val isPaste = incoming.length - customProxyHost.length > 1
                                                    val parsed = if (isPaste) NativeProxyController.parseEndpoint(incoming) else null
                                                    if (parsed != null) {
                                                        customProxyHost = parsed.host
                                                        parsed.port?.let { customProxyPort = it.toString() }
                                                        when (parsed.mode) {
                                                            NativeProxyController.Mode.SOCKS5 -> proxyModeName = PerLinkProxyMode.SOCKS5.name
                                                            NativeProxyController.Mode.HTTP -> proxyModeName = PerLinkProxyMode.HTTP.name
                                                            else -> Unit
                                                        }
                                                    } else {
                                                        customProxyHost = incoming.trim()
                                                    }
                                                },
                                                label = stringResource(R.string.proxy_host),
                                                ltr = true,
                                                modifier = Modifier.weight(0.66f)
                                            )
                                            CompactDialogField(
                                                value = customProxyPort,
                                                onValueChange = { incoming ->
                                                    customProxyPort = incoming.filter(Char::isDigit).take(5)
                                                },
                                                label = stringResource(R.string.proxy_port),
                                                ltr = true,
                                                keyboardType = KeyboardType.Number,
                                                modifier = Modifier.weight(0.34f)
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            CompactDialogField(
                                                value = customProxyUsername,
                                                onValueChange = { customProxyUsername = it.take(256) },
                                                label = stringResource(R.string.proxy_username),
                                                ltr = true,
                                                modifier = Modifier.weight(1f)
                                            )
                                            CompactDialogField(
                                                value = customProxyPassword,
                                                onValueChange = { customProxyPassword = it },
                                                label = stringResource(R.string.proxy_password_label),
                                                ltr = true,
                                                isPassword = true,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }

                                        if (!isCustomProxyValid && (customProxyHost.isNotBlank() || customProxyPort.isNotBlank())) {
                                            Text(
                                                text = stringResource(R.string.proxy_test_invalid),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }
                                }

                                if (onPickTorrentFile != null) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            torrentFilePicker.launch(
                                                arrayOf("application/x-bittorrent", "application/octet-stream", "*/*")
                                            )
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(38.dp)
                                    ) {
                                        CategoryGlyph(
                                            kind = FileGlyphKind.TORRENT,
                                            tint = MaterialTheme.colorScheme.primary,
                                            size = 16.dp
                                        )
                                        Spacer(Modifier.width(7.dp))
                                        Text(
                                            text = stringResource(R.string.add_pick_torrent_file),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(0.36f)
                        .height(42.dp)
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
                    enabled = url.isNotBlank() && (isMagnet || ((!isHttp || allowHttp) && isCustomProxyValid)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(0.64f)
                        .height(42.dp),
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
                        onStartRequested?.invoke()
                        viewModel.enqueueDownload(
                            rawUrl = url,
                            customFileName = effectiveCustomName,
                            connections = connections.coerceIn(0, maxConnections),
                            speedLimitKbps = 0L,
                            expectedSha256 = expectedSha256,
                            allowInsecureHttp = allowHttp,
                            userAgent = initialUserAgent,
                            referer = initialReferer,
                            originHost = initialOriginHost,
                            cookie = if (attachCookies) initialCookie else null,
                            isPrivate = initialIsPrivate,
                            enqueueMode = enqueueMode,
                            forceManualStart = enqueueMode == EnqueueMode.START_NOW && outsideScheduleNow,
                            proxyMode = selectedProxyMode,
                            proxyHost = customProxyHost.takeIf { isCustomProxySelected },
                            proxyPort = if (isCustomProxySelected) (customProxyPort.toIntOrNull() ?: 0) else 0,
                            proxyUsername = customProxyUsername.takeIf { isCustomProxySelected },
                            proxyPassword = customProxyPassword.takeIf { isCustomProxySelected },
                            originPageUrl = initialOriginPageUrl,
                            onEnqueued = onEnqueued
                        )
                        if (onEnqueued == null) {
                            onDismiss()
                        }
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
}
@Composable
internal fun AddSheetBulkContent(
    initialText: String = "",
    viewModel: TylosViewModel,
    onStartRequested: (() -> Unit)? = null,
    onCompleted: ((String) -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val settings by viewModel.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboardEmptyMsg = stringResource(R.string.browser_clipboard_empty)

    var bulkText by rememberSaveable(initialText) { mutableStateOf(initialText) }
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
            if (outsideScheduleNow) EnqueueMode.SCHEDULE_QUEUE else EnqueueMode.START_NOW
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

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        OutlinedTextField(
            value = bulkText,
            onValueChange = { bulkText = it },
            placeholder = { Text(stringResource(R.string.hint_bulk_urls)) },
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
        )
    }

    if ('*' in bulkText) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CompactDialogField(
                value = wildcardFrom,
                onValueChange = { wildcardFrom = it.filter { ch -> ch.isDigit() || ch == '-' } },
                label = stringResource(R.string.bulk_range_from),
                ltr = true,
                keyboardType = KeyboardType.Number,
                modifier = Modifier.weight(1f)
            )
            CompactDialogField(
                value = wildcardTo,
                onValueChange = { wildcardTo = it.filter { ch -> ch.isDigit() || ch == '-' } },
                label = stringResource(R.string.bulk_range_to),
                ltr = true,
                keyboardType = KeyboardType.Number,
                modifier = Modifier.weight(1f)
            )
            CompactDialogField(
                value = wildcardPadding,
                onValueChange = { wildcardPadding = it.filter(Char::isDigit).take(2) },
                label = stringResource(R.string.bulk_range_padding),
                ltr = true,
                keyboardType = KeyboardType.Number,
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
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier.height(34.dp)
        ) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.action_import_txt),
                style = MaterialTheme.typography.labelMedium
            )
        }
        FilledTonalButton(
            onClick = {
                val pasted = viewModel.readClipboardTextOnUserTap()
                if (!pasted.isNullOrBlank()) {
                    bulkText = listOf(bulkText.trimEnd(), pasted.trim())
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                } else {
                    viewModel.showBanner(clipboardEmptyMsg)
                }
            },
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier.height(34.dp)
        ) {
            ClipboardPasteGlyph(
                color = MaterialTheme.colorScheme.primary,
                size = 13.dp
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = stringResource(R.string.action_paste),
                style = MaterialTheme.typography.labelMedium
            )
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
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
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

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedButton(
            onClick = onDismiss,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .weight(0.36f)
                .height(42.dp)
        ) {
            Text(stringResource(R.string.common_cancel))
        }
        val actionLabel = when (enqueueMode) {
            EnqueueMode.START_NOW -> stringResource(R.string.action_start)
            EnqueueMode.ADD_PAUSED -> stringResource(R.string.enqueue_action_add_paused)
            EnqueueMode.SCHEDULE_QUEUE -> stringResource(R.string.enqueue_action_schedule)
        }
        val countLabel = LocaleNumbers.integer(locale).format(parsed.accepted.size.toLong())
        Button(
            enabled = parsed.accepted.isNotEmpty() && !bulkComputing,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .weight(0.64f)
                .height(42.dp),
            onClick = {
                onStartRequested?.invoke()
                viewModel.importBulkUrls(
                    rawText = expandedInput,
                    allowInsecureHttp = allowHttp,
                    enqueueMode = enqueueMode,
                    onCompleted = onCompleted
                )
                if (onCompleted == null) {
                    onDismiss()
                }
            }
        ) {
            Text(
                text = "$actionLabel ($countLabel)",
                fontWeight = FontWeight.Bold
            )
        }
    }
}

