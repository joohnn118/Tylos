package com.udm.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import com.udm.designsystem.UdmSwitch as Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.paging.compose.collectAsLazyPagingItems
import com.udm.R
import com.udm.archive.ArchiveFormatDetector
import com.udm.browser.BrowserSearchEngine
import com.udm.browser.TylosBrowserScreen
import com.udm.capture.CategoryIndex
import com.udm.common.AnimationLevel
import com.udm.common.BidiText
import com.udm.common.ByteFormat
import com.udm.common.CalendarSystem
import com.udm.common.ContextLocale
import com.udm.common.CornerStyle
import com.udm.common.DownloadStatus
import com.udm.common.DuplicatePolicy
import com.udm.common.ExecutionHost
import com.udm.common.LatinText
import com.udm.common.LayoutDensity
import com.udm.common.LocaleNumbers
import com.udm.common.LogRetentionPolicy
import com.udm.common.NetworkType
import com.udm.common.ProgressStyle
import com.udm.common.SpeedFormat
import com.udm.common.ThemeMode
import com.udm.common.UdmDateFormatter
import com.udm.data.AnalyticsDao
import com.udm.data.DownloadEntity
import com.udm.data.LocaleController
import com.udm.data.SpeedSampleEntity
import com.udm.designsystem.LivingStreamsProgress
import com.udm.designsystem.StatusBadge
import com.udm.designsystem.ThemeTokenSlot
import com.udm.designsystem.ThemeTokens
import com.udm.designsystem.TylosTheme
import com.udm.designsystem.UdmCard
import com.udm.designsystem.UdmEmptyState
import com.udm.designsystem.UdmFileNameText
import com.udm.designsystem.UdmProgressBar
import com.udm.download.DataSyncQuotaAdvisor
import com.udm.download.HostCoordinator
import com.udm.network.NativeProxyController
import com.udm.network.NetworkModule
import com.udm.network.SiteProfileCodec
import com.udm.network.WebViewProxyStatus
import com.udm.storage.CategoryFolderRouter
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
@Composable
fun BrowserScreen(
    viewModel: TylosViewModel,
    onNavigateToDownloads: () -> Unit = {},
    onOpenMagnet: (String) -> Unit = {},
    bottomNavClearance: Dp = 0.dp,
    onImmersiveModeChange: (Boolean) -> Unit = {}
) {
    TylosBrowserScreen(
        tylosViewModel = viewModel,
        onNavigateToDownloads = onNavigateToDownloads,
        onOpenMagnet = onOpenMagnet,
        bottomNavClearance = bottomNavClearance,
        onImmersiveModeChange = onImmersiveModeChange
    )
}
@Suppress("UNUSED_PARAMETER")
@Composable
fun ToolsAndFilesScreen(
    viewModel: TylosViewModel,
    onPreviewArchive: (DownloadEntity) -> Unit = {},
    focusUpdateToken: Int = 0,
    onConsumedFocusUpdate: () -> Unit = {}
) {
    var subTab by rememberSaveable { mutableIntStateOf(0) }
    val safeTab = subTab.coerceIn(0, 2)
    LaunchedEffect(focusUpdateToken) {
        if (focusUpdateToken > 0) {
            subTab = 0
        }
    }
    val tabs = listOf(
        stringResource(R.string.tab_preferences),
        stringResource(R.string.tab_theme_studio),
        stringResource(R.string.tab_analytics)
    )
    val isLightTheme = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val barShape = RoundedCornerShape(14.dp)
    val lightShadowTint = Color(0xFF0F172A).copy(alpha = 0.08f)
    val primary = MaterialTheme.colorScheme.primary

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            shape = barShape,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            border = BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isLightTheme) 0.55f else 0.36f)
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .then(
                    if (isLightTheme) {
                        Modifier.shadow(
                            elevation = 1.5.dp,
                            shape = barShape,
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
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEachIndexed { index, title ->
                    val selected = safeTab == index
                    Surface(
                        onClick = { subTab = index },
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) {
                            primary.copy(alpha = if (isLightTheme) 0.14f else 0.18f)
                        } else {
                            Color.Transparent
                        },
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
        when (safeTab) {
            0 -> SettingsSection(
                viewModel = viewModel,
                focusUpdateToken = focusUpdateToken,
                onConsumedFocusUpdate = onConsumedFocusUpdate
            )
            1 -> ThemeStudioSection(viewModel)
            else -> AnalyticsSection(viewModel)
        }
    }
}
@Composable
private fun AnalyticsSection(viewModel: TylosViewModel) {
    val context = LocalContext.current
    val selectedRange by viewModel.analyticsTimeRange.collectAsState()
    val totalBytes by viewModel.analyticsTotalBytes.collectAsState()
    val completedCount by viewModel.analyticsCompletedCount.collectAsState()
    val failedCount by viewModel.analyticsFailedCount.collectAsState()
    val peakSpeed by viewModel.analyticsPeakSpeed.collectAsState()
    val avgSpeed by viewModel.analyticsAvgSpeed.collectAsState()
    val networkUsage by viewModel.analyticsNetworkUsage.collectAsState()
    val allDownloads by viewModel.allDownloads.collectAsState()
    val selectedChartId by viewModel.effectiveChartDownloadId.collectAsState()
    val speedSamples by viewModel.chartSpeedSamples.collectAsState()
    val locale = ContextLocale.of(context)
    val tokens = TylosTheme.tokens
    val isLightTheme = MaterialTheme.colorScheme.background.luminance() > 0.5f
    var showResetConfirm by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp)
    ) {
        item(key = "analytics_range_header") {
            val rangeShape = RoundedCornerShape(12.dp)
            val lightShadowTint = Color(0xFF0F172A).copy(alpha = 0.08f)
            Surface(
                shape = rangeShape,
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isLightTheme) 0.52f else 0.36f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (isLightTheme) {
                            Modifier.shadow(
                                elevation = 1.5.dp,
                                shape = rangeShape,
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
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val ranges = remember {
                        listOf(
                            AnalyticsTimeRange.TODAY to R.string.analytics_range_today,
                            AnalyticsTimeRange.SEVEN_DAYS to R.string.analytics_range_7d,
                            AnalyticsTimeRange.THIRTY_DAYS to R.string.analytics_range_30d,
                            AnalyticsTimeRange.ALL to R.string.analytics_range_all
                        )
                    }
                    ranges.forEach { (range, labelRes) ->
                        val selected = selectedRange == range
                        Surface(
                            onClick = { viewModel.selectAnalyticsTimeRange(range) },
                            shape = RoundedCornerShape(9.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary.copy(alpha = if (isLightTheme) 0.14f else 0.20f)
                            } else {
                                Color.Transparent
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(labelRes),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) MaterialTheme.colorScheme.primary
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
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AnalyticsBentoStatCard(
                    label = stringResource(R.string.analytics_total_downloaded),
                    value = ByteFormat.format(totalBytes, locale),
                    railColor = MaterialTheme.colorScheme.primary,
                    valueColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                AnalyticsBentoStatCard(
                    label = stringResource(R.string.analytics_peak_speed),
                    value = SpeedFormat.format(peakSpeed, locale),
                    railColor = tokens.statusColor(DownloadStatus.ACTIVE),
                    modifier = Modifier.weight(1f)
                )
            }
        }

        item {
            val nf = LocaleNumbers.integer(locale)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AnalyticsBentoStatCard(
                    label = stringResource(R.string.analytics_avg_speed),
                    value = SpeedFormat.format(avgSpeed, locale),
                    railColor = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.weight(1f)
                )
                AnalyticsBentoStatCard(
                    label = stringResource(R.string.analytics_completed_failed),
                    value = BidiText.ltr("${nf.format(completedCount.toLong())} / ${nf.format(failedCount.toLong())}"),
                    railColor = tokens.statusColor(DownloadStatus.COMPLETED),
                    modifier = Modifier.weight(1f)
                )
            }
        }
        // Speed History Chart (recent active/transferred items + downsampled high-scale plot)
        item {
            val recentChartItems = remember(allDownloads, selectedChartId) {
                val base = allDownloads
                    .filter { it.status == DownloadStatus.ACTIVE || it.downloadedBytes > 0L }
                    .sortedByDescending { it.finishedAt ?: it.startedAt ?: it.createdAt }
                    .take(8)
                    .toMutableList()
                if (selectedChartId != null && base.none { it.id == selectedChartId }) {
                    allDownloads.firstOrNull { it.id == selectedChartId }?.let { base.add(0, it) }
                }
                if (base.isEmpty()) allDownloads.take(8) else base
            }
            UdmCard {
                Text(
                    text = stringResource(R.string.analytics_speed_chart_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                if (recentChartItems.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        recentChartItems.forEach { item ->
                            FilterChip(
                                selected = item.id == selectedChartId,
                                onClick = { viewModel.selectChartDownload(item.id) },
                                shape = RoundedCornerShape(9.dp),
                                label = {
                                    Text(
                                        text = BidiText.auto(formatCompactFileName(item.fileName, 22)),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 156.dp)
                                    )
                                }
                            )
                        }
                    }
                }
                SpeedLineChart(
                    samples = speedSamples,
                    locale = locale,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                )
            }
        }
        // Network Breakdown (Wi-Fi / Cellular / Ethernet)
        if (networkUsage.isNotEmpty()) {
            val totalNetworkBytes = networkUsage.sumOf { it.totalBytes }.coerceAtLeast(1L)
            item {
                UdmCard {
                    Text(
                        text = stringResource(R.string.analytics_network_split),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    networkUsage.forEach { row ->
                        val fraction = (row.totalBytes.toFloat() / totalNetworkBytes.toFloat()).coerceIn(0f, 1f)
                        val barColor = when (row.networkType) {
                            NetworkType.WIFI -> MaterialTheme.colorScheme.primary
                            NetworkType.CELLULAR -> MaterialTheme.colorScheme.secondary
                            else -> tokens.statusColor(DownloadStatus.ACTIVE)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = networkTypeLabel(row.networkType),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = ByteFormat.format(row.totalBytes, locale),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(barColor.copy(alpha = 0.14f))
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction)
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(barColor)
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "analytics_reset_footer") {
            OutlinedButton(
                onClick = { showResetConfirm = true },
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp)
                    .height(40.dp)
            ) {
                Text(
                    text = stringResource(R.string.action_reset),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            shape = RoundedCornerShape(18.dp),
            title = { Text(stringResource(R.string.analytics_reset_title)) },
            text = { Text(stringResource(R.string.analytics_reset_desc)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.resetAnalyticsStats()
                        showResetConfirm = false
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.action_reset))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun AnalyticsBentoStatCard(
    label: String,
    value: String,
    railColor: Color,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier
) {
    val tokens = TylosTheme.tokens
    val isLightTheme = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val cardShape = RoundedCornerShape(tokens.cardCornerRadius)
    val lightShadowTint = Color(0xFF0F172A).copy(alpha = 0.08f)

    Surface(
        shape = cardShape,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f)),
        modifier = modifier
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
    ) {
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
                .padding(start = 15.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.ExtraBold,
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
@Composable
private fun SpeedLineChart(
    samples: List<SpeedSampleEntity>,
    locale: Locale,
    modifier: Modifier = Modifier
) {
    val capped = remember(samples) {
        samples.takeLast(AnalyticsDao.MAX_CHART_POINTS)
    }
    if (capped.size < 2) {
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.analytics_chart_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    val plotSeries = remember(capped) {
        val targetBuckets = 72
        if (capped.size <= targetBuckets) {
            capped.map { it.bytesPerSecond }
        } else {
            val out = ArrayList<Long>(targetBuckets)
            val step = capped.size.toDouble() / targetBuckets.toDouble()
            for (b in 0 until targetBuckets) {
                val from = (b * step).toInt().coerceIn(0, capped.lastIndex)
                val to = (((b + 1) * step).toInt()).coerceIn(from + 1, capped.size)
                var sum = 0L
                for (k in from until to) {
                    sum += capped[k].bytesPerSecond
                }
                out.add(sum / (to - from).coerceAtLeast(1))
            }
            out
        }
    }

    val maxBps = remember(capped) {
        capped.maxOf { it.bytesPerSecond }.coerceAtLeast(1L)
    }
    val avgBps = remember(capped) {
        val nonZero = capped.filter { it.bytesPerSecond > 0L }
        if (nonZero.isEmpty()) 0L else nonZero.sumOf { it.bytesPerSecond } / nonZero.size
    }
    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = SpeedFormat.format(maxBps, locale),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (avgBps > 0L) {
                Text(
                    text = "${stringResource(R.string.analytics_avg_speed)}: ${SpeedFormat.format(avgBps, locale)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Canvas(modifier = modifier) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val padTop = 8.dp.toPx()
            val padBottom = 8.dp.toPx()
            val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

            for (i in 0..2) {
                val y = padTop + (plotH * i / 2f)
                drawLine(
                    color = gridColor,
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = 1.dp.toPx()
                )
            }

            val stepX = w / (plotSeries.size - 1).coerceAtLeast(1)
            val linePath = Path()
            val fillPath = Path()

            plotSeries.forEachIndexed { idx, bps ->
                val x = idx * stepX
                val ratio = (bps.toFloat() / maxBps.toFloat()).coerceIn(0f, 1f)
                val y = padTop + plotH * (1f - ratio)
                if (idx == 0) {
                    linePath.moveTo(x, y)
                    fillPath.moveTo(x, padTop + plotH)
                    fillPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
                if (idx == plotSeries.lastIndex) {
                    fillPath.lineTo(x, padTop + plotH)
                    fillPath.close()
                }
            }
            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        lineColor.copy(alpha = 0.28f),
                        lineColor.copy(alpha = 0.02f)
                    )
                )
            )
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )
        }
    }
}

@Composable
private fun networkTypeLabel(type: NetworkType): String = when (type) {
    NetworkType.WIFI -> stringResource(R.string.network_type_wifi)
    NetworkType.CELLULAR -> stringResource(R.string.network_type_cellular)
    NetworkType.ETHERNET -> stringResource(R.string.network_type_ethernet)
    NetworkType.NONE, NetworkType.OTHER -> stringResource(R.string.network_type_other)
}

@Composable
private fun logRetentionLabel(policy: LogRetentionPolicy): String = when (policy) {
    LogRetentionPolicy.OFF -> stringResource(R.string.retention_off)
    LogRetentionPolicy.SEVEN_DAYS -> stringResource(R.string.retention_7_days)
    LogRetentionPolicy.THIRTY_DAYS -> stringResource(R.string.retention_30_days)
    LogRetentionPolicy.NINETY_DAYS -> stringResource(R.string.retention_90_days)
    LogRetentionPolicy.FOREVER -> stringResource(R.string.retention_forever)
}

private fun slotDisplayLabel(slot: ThemeTokenSlot, isFa: Boolean): String = when (slot) {
    ThemeTokenSlot.PRIMARY -> if (isFa) "رنگ اصلی / دکمه‌ها" else "Primary / Buttons"
    ThemeTokenSlot.SECONDARY -> if (isFa) "رنگ تأکید (Accent)" else "Secondary / Accent"
    ThemeTokenSlot.BACKGROUND -> if (isFa) "پس‌زمینه کل صفحه" else "Background"
    ThemeTokenSlot.SURFACE -> if (isFa) "کارت‌ها و پنل‌ها" else "Surface / Cards"
    ThemeTokenSlot.NAVIGATION_BAR -> if (isFa) "نوار ناوبری پایین" else "Navigation Bar"
    ThemeTokenSlot.TEXT_PRIMARY -> if (isFa) "متن اصلی" else "Text Primary"
    ThemeTokenSlot.TEXT_SECONDARY -> if (isFa) "متن فرعی" else "Text Secondary"
    ThemeTokenSlot.ACTIVE -> if (isFa) "وضعیت: فعال" else "Status: Active"
    ThemeTokenSlot.QUEUED -> if (isFa) "وضعیت: در صف" else "Status: Queued"
    ThemeTokenSlot.PAUSED -> if (isFa) "وضعیت: متوقف" else "Status: Paused"
    ThemeTokenSlot.COMPLETED -> if (isFa) "وضعیت: کامل‌شده" else "Status: Completed"
    ThemeTokenSlot.FAILED -> if (isFa) "وضعیت: ناموفق" else "Status: Failed"
    ThemeTokenSlot.VERIFYING -> if (isFa) "وضعیت: در حال بررسی" else "Status: Verifying"
    ThemeTokenSlot.PUBLISHING -> if (isFa) "وضعیت: نهایی‌سازی" else "Status: Publishing"
}
@Composable
private fun ThemeStudioSection(viewModel: TylosViewModel) {
    val context = LocalContext.current
    val isFa = ContextLocale.of(context).language == "fa"
    val activeTokens by viewModel.activeThemeTokens.collectAsState()
    val savedThemes by viewModel.savedThemes.collectAsState()
    val settings by viewModel.settings.collectAsState()

    var studioTab by rememberSaveable { mutableIntStateOf(0) }
    var draftTokens by remember { mutableStateOf(activeTokens) }
    var hasInitializedDraft by remember { mutableStateOf(false) }
    var selectedSlot by remember { mutableStateOf(ThemeTokenSlot.PRIMARY) }
    var themeName by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(activeTokens) {
        if (!hasInitializedDraft) {
            draftTokens = activeTokens
            hasInitializedDraft = true
        } else {
            draftTokens = draftTokens.copy(
                density = activeTokens.density,
                animationLevel = activeTokens.animationLevel,
                cornerStyle = activeTokens.cornerStyle,
                progressStyle = activeTokens.progressStyle,
                fontScale = activeTokens.fontScale,
                usePersianFont = activeTokens.usePersianFont
            )
        }
    }

    val studioTabs = listOf(
        stringResource(R.string.theme_studio_tab_presets),
        stringResource(R.string.theme_studio_tab_colors),
        stringResource(R.string.theme_studio_tab_style)
    )

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 20.dp)
    ) {
        // Compact Isolated Live Preview
        item(key = "theme_preview") {
            TylosTheme(tokens = draftTokens, themeMode = settings.themeMode) {
                UdmCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isFa) "پیش‌نمایش زنده پوسته" else "Live Theme Preview",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        StatusBadge(
                            status = DownloadStatus.ACTIVE,
                            label = if (isFa) "در حال دریافت" else "Active"
                        )
                    }
                    Text(
                        text = "Ubuntu-24.04.1-desktop-amd64.iso",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    UdmProgressBar(
                        fraction = 0.68f,
                        indicatorColor = draftTokens.statusColor(DownloadStatus.ACTIVE),
                        segmentCount = 4
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {},
                            shape = RoundedCornerShape((draftTokens.cardCornerRadius.value * 0.75f).dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                        ) {
                            Text(if (isFa) "دکمه اصلی" else "Primary", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = {},
                            shape = RoundedCornerShape((draftTokens.cardCornerRadius.value * 0.75f).dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                        ) {
                            Text(if (isFa) "دکمه فرعی" else "Secondary", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        // Studio Sub-Tabs Capsule
        item(key = "theme_studio_tabs") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                studioTabs.forEachIndexed { idx, label ->
                    val selected = studioTab == idx
                    Surface(
                        onClick = { studioTab = idx },
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 9.dp, horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        when (studioTab) {
            0 -> {
                // Tab 0: Theme Mode, Built-in Presets & Saved Profiles
                item(key = "presets_card") {
                    UdmCard {
                        Text(stringResource(R.string.theme_mode_label), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ThemeMode.entries.forEach { mode ->
                                val label = when (mode) {
                                    ThemeMode.LIGHT -> if (isFa) "روشن (پیش‌فرض)" else "Light"
                                    ThemeMode.SYSTEM -> if (isFa) "سیستم" else "System"
                                    ThemeMode.DARK -> if (isFa) "تیره" else "Dark"
                                }
                                FilterChip(
                                    selected = settings.themeMode == mode,
                                    onClick = { viewModel.setThemeMode(mode) },
                                    label = { Text(label) }
                                )
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (isFa) "پوسته‌های آماده" else "Built-in Presets",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ThemeTokens.builtInPresets.chunked(2).forEach { rowPresets ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    rowPresets.forEach { preset ->
                                        val isSelected = settings.activeThemeId == preset.id
                                        val bgCol = ThemeTokens.parseColor(preset.tokens.backgroundHex)
                                        val surfCol = ThemeTokens.parseColor(preset.tokens.surfaceHex)
                                        val priCol = ThemeTokens.parseColor(preset.tokens.primaryHex)
                                        val secCol = ThemeTokens.parseColor(preset.tokens.secondaryHex)
                                        val textCol = ThemeTokens.parseColor(preset.tokens.textPrimaryHex)

                                        Surface(
                                            onClick = {
                                                viewModel.applyThemeProfile(preset.id)
                                                draftTokens = preset.tokens.copy(
                                                    density = draftTokens.density,
                                                    animationLevel = draftTokens.animationLevel,
                                                    cornerStyle = draftTokens.cornerStyle,
                                                    progressStyle = draftTokens.progressStyle,
                                                    fontScale = draftTokens.fontScale,
                                                    usePersianFont = draftTokens.usePersianFont
                                                )
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                            color = bgCol,
                                            tonalElevation = 0.dp,
                                            shadowElevation = 0.dp,
                                            border = BorderStroke(
                                                width = if (isSelected) 2.dp else 1.dp,
                                                color = if (isSelected) priCol else textCol.copy(alpha = 0.18f)
                                            ),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(10.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                                        Box(
                                                            modifier = Modifier
                                                                .size(16.dp)
                                                                .clip(CircleShape)
                                                                .background(priCol)
                                                        )
                                                        Box(
                                                            modifier = Modifier
                                                                .size(16.dp)
                                                                .clip(CircleShape)
                                                                .background(secCol)
                                                        )
                                                        Box(
                                                            modifier = Modifier
                                                                .size(16.dp)
                                                                .clip(CircleShape)
                                                                .background(surfCol)
                                                                .border(1.dp, textCol.copy(alpha = 0.25f), CircleShape)
                                                        )
                                                    }
                                                    if (isSelected) {
                                                        Box(
                                                            modifier = Modifier
                                                                .size(18.dp)
                                                                .clip(CircleShape)
                                                                .background(priCol),
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Default.Check,
                                                                contentDescription = null,
                                                                tint = ThemeTokens.autoOnColor(priCol),
                                                                modifier = Modifier.size(12.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                                Text(
                                                    text = if (isFa) preset.nameFa else preset.nameEn,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                                    color = textCol,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                    if (rowPresets.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                viewModel.resetToDefaultTheme()
                                draftTokens = ThemeTokens.DefaultLight
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.action_reset))
                        }
                    }
                }

                if (savedThemes.isNotEmpty()) {
                    item(key = "saved_themes_header") {
                        Text(
                            stringResource(R.string.theme_saved_profiles),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(savedThemes, key = { it.id }) { profile ->
                        UdmCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(profile.name, fontWeight = FontWeight.SemiBold)
                                Row {
                                    TextButton(onClick = {
                                        viewModel.applyThemeProfile(profile.id)
                                        ThemeTokens.fromJson(profile.tokensJson)?.let { draftTokens = it }
                                    }) {
                                        Text(stringResource(R.string.action_apply))
                                    }
                                    if (!profile.isBuiltIn) {
                                        IconButton(onClick = { viewModel.deleteCustomTheme(profile.id) }) {
                                            Icon(Icons.Default.Delete, contentDescription = null)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                // Tab 1: Full HSV Color Picker + WCAG Contrast + Save Custom Profile
                item(key = "color_picker_card") {
                    val findings = remember(draftTokens) { ThemeTokens.auditContrast(draftTokens) }
                    UdmCard {
                        Text(
                            text = if (isFa) "جدول انتخاب رنگ کامل" else "Full Color Table & Picker",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ThemeTokenSlot.entries.forEach { slot ->
                                val slotColor = ThemeTokens.parseColor(draftTokens.colorHexFor(slot))
                                FilterChip(
                                    selected = selectedSlot == slot,
                                    onClick = { selectedSlot = slot },
                                    label = { Text(slotDisplayLabel(slot, isFa)) },
                                    leadingIcon = {
                                        Box(
                                            modifier = Modifier
                                                .size(14.dp)
                                                .clip(CircleShape)
                                                .background(slotColor)
                                                .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), CircleShape)
                                        )
                                    }
                                )
                            }
                        }

                        FullHsvColorPicker(
                            currentHex = draftTokens.colorHexFor(selectedSlot),
                            isFa = isFa,
                            onColorChanged = { newHex ->
                                draftTokens = draftTokens.withSlotColor(selectedSlot, newHex)
                            }
                        )

                        if (findings.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            findings.forEach { finding ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val ratioText = BidiText.ltr(
                                        "%.2f:1 / %.1f:1".format(finding.currentRatio, finding.requiredRatio)
                                    )
                                    Text(
                                        text = "${slotDisplayLabel(finding.slot, isFa)}: $ratioText",
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = {
                                        draftTokens = draftTokens.withSlotColor(finding.slot, finding.suggestedHex)
                                    }) {
                                        Text(stringResource(R.string.action_auto_fix))
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                        OutlinedTextField(
                            value = themeName,
                            onValueChange = { themeName = it },
                            label = { Text(stringResource(R.string.theme_custom_name)) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Button(
                            onClick = {
                                viewModel.saveAndApplyCustomTheme(
                                    name = themeName,
                                    tokens = draftTokens
                                )
                                themeName = ""
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.action_save_apply_theme))
                        }
                    }
                }
            }

            else -> {
                // Tab 2: Live Progress Style, Corner Shape, Density, Animation & Font Scale
                item(key = "style_font_card") {
                    UdmCard {
                        Text(
                            text = if (isFa) "سبک نمایش پیشرفت" else "Progress Style",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ProgressStyle.entries.forEach { style ->
                                val label = when (style) {
                                    ProgressStyle.LIVING_STREAMS -> if (isFa) "جریان‌های زنده" else "Living Streams"
                                    ProgressStyle.CLASSIC_BAR -> if (isFa) "نوار کلاسیک" else "Classic Bar"
                                    ProgressStyle.THIN_LINE -> if (isFa) "خط باریک" else "Thin Line"
                                    ProgressStyle.RING -> if (isFa) "حلقه‌ای" else "Ring"
                                    ProgressStyle.NUMERIC -> if (isFa) "عددی" else "Numeric"
                                }
                                FilterChip(
                                    selected = draftTokens.progressStyle == style,
                                    onClick = {
                                        draftTokens = draftTokens.copy(progressStyle = style)
                                        viewModel.setProgressStyle(style)
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }

                        Text(
                            text = if (isFa) "گردی گوشه‌ها" else "Corner Style",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CornerStyle.entries.forEach { corner ->
                                val label = when (corner) {
                                    CornerStyle.SHARP -> if (isFa) "تیز" else "Sharp"
                                    CornerStyle.SOFT -> if (isFa) "نرم" else "Soft"
                                    CornerStyle.ROUND -> if (isFa) "گرد" else "Round"
                                    CornerStyle.PILL -> if (isFa) "کپسولی" else "Pill"
                                }
                                FilterChip(
                                    selected = draftTokens.cornerStyle == corner,
                                    onClick = {
                                        draftTokens = draftTokens.copy(cornerStyle = corner)
                                        viewModel.setCornerStyle(corner)
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }

                        Text(
                            stringResource(R.string.theme_density_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            LayoutDensity.entries.forEach { d ->
                                val label = when (d) {
                                    LayoutDensity.COMPACT -> if (isFa) "فشرده" else "Compact"
                                    LayoutDensity.STANDARD -> if (isFa) "استاندارد" else "Standard"
                                    LayoutDensity.COMFORTABLE -> if (isFa) "راحت" else "Comfortable"
                                }
                                FilterChip(
                                    selected = draftTokens.density == d,
                                    onClick = {
                                        draftTokens = draftTokens.copy(density = d)
                                        viewModel.setLayoutDensity(d)
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }

                        Text(
                            text = if (isFa) "سطح انیمیشن" else "Animation Level",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AnimationLevel.entries.forEach { anim ->
                                val label = when (anim) {
                                    AnimationLevel.FULL -> if (isFa) "کامل" else "Full"
                                    AnimationLevel.REDUCED -> if (isFa) "کاهش‌یافته" else "Reduced"
                                    AnimationLevel.OFF -> if (isFa) "خاموش" else "Off"
                                }
                                FilterChip(
                                    selected = draftTokens.animationLevel == anim,
                                    onClick = {
                                        draftTokens = draftTokens.copy(animationLevel = anim)
                                        viewModel.setAnimationLevel(anim)
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }

                        val scaleDisplay = BidiText.ltr("%.2f×".format(draftTokens.fontScale))
                        Text(
                            text = if (isFa) "اندازه فونت: $scaleDisplay" else "Font Scale: $scaleDisplay",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Slider(
                            value = draftTokens.fontScale,
                            onValueChange = { draftTokens = draftTokens.copy(fontScale = it) },
                            onValueChangeFinished = { viewModel.setFontScale(draftTokens.fontScale) },
                            valueRange = 0.85f..1.35f
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FullHsvColorPicker(
    currentHex: String,
    isFa: Boolean,
    onColorChanged: (String) -> Unit
) {
    fun hexToHsv(hex: String): Triple<Float, Float, Float> {
        val parsed = ThemeTokens.parseColor(hex)
        val array = FloatArray(3)
        android.graphics.Color.RGBToHSV(
            (parsed.red * 255).toInt(),
            (parsed.green * 255).toInt(),
            (parsed.blue * 255).toInt(),
            array
        )
        return Triple(array[0], array[1], array[2])
    }

    var hue by remember { mutableFloatStateOf(hexToHsv(currentHex).first) }
    var saturation by remember { mutableFloatStateOf(hexToHsv(currentHex).second) }
    var value by remember { mutableFloatStateOf(hexToHsv(currentHex).third) }
    var hexInput by remember { mutableStateOf(currentHex) }
    var lastEmittedHex by remember { mutableStateOf(currentHex) }

    LaunchedEffect(currentHex) {
        if (!currentHex.equals(lastEmittedHex, ignoreCase = true)) {
            val (h, s, v) = hexToHsv(currentHex)
            hue = h
            saturation = s
            value = v
            hexInput = currentHex
            lastEmittedHex = currentHex
        }
    }

    fun emitHsv(h: Float, s: Float, v: Float) {
        hue = h.coerceIn(0f, 360f)
        saturation = s.coerceIn(0f, 1f)
        value = v.coerceIn(0f, 1f)
        val newColor = Color.hsv(hue, saturation, value)
        val newHex = ThemeTokens.toHex(newColor)
        hexInput = newHex
        lastEmittedHex = newHex
        onColorChanged(newHex)
    }

    fun applyExplicitHex(hex: String) {
        val (h, s, v) = hexToHsv(hex)
        hue = h
        saturation = s
        value = v
        hexInput = hex
        lastEmittedHex = hex
        onColorChanged(hex)
    }

    val quickSwatches = remember {
        listOf(
            "#38BDF8", "#2563EB", "#6366F1", "#A855F7",
            "#EC4899", "#EF4444", "#F59E0B", "#10B981",
            "#14B8A6", "#F8FAFC", "#1E293B", "#000000"
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 2D Saturation (X) x Brightness/Value (Y) Color Canvas
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(175.dp)
                .clip(RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .pointerInput(hue) {
                    detectTapGestures { offset ->
                        val s = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        val v = 1f - (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                        emitHsv(hue, s, v)
                    }
                }
                .pointerInput(hue) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val s = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        val v = 1f - (change.position.y / size.height.toFloat()).coerceIn(0f, 1f)
                        emitHsv(hue, s, v)
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val hueColor = Color.hsv(hue, 1f, 1f)
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.White, hueColor)
                    )
                )
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black)
                    )
                )

                val cx = saturation * size.width
                val cy = (1f - value) * size.height
                drawCircle(
                    color = Color.White,
                    radius = 9.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.5.dp.toPx())
                )
                drawCircle(
                    color = Color.Black,
                    radius = 11.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.dp.toPx())
                )
            }
        }

        // 1D Rainbow Hue Spectrum Slider
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .clip(CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                .pointerInput(saturation, value) {
                    detectTapGestures { offset ->
                        val h = ((offset.x / size.width.toFloat()) * 360f).coerceIn(0f, 360f)
                        emitHsv(h, saturation, value)
                    }
                }
                .pointerInput(saturation, value) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val h = ((change.position.x / size.width.toFloat()) * 360f).coerceIn(0f, 360f)
                        emitHsv(h, saturation, value)
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val rainbow = listOf(
                    Color.Red,
                    Color.Yellow,
                    Color.Green,
                    Color.Cyan,
                    Color.Blue,
                    Color.Magenta,
                    Color.Red
                )
                drawRect(brush = Brush.horizontalGradient(rainbow))
                val hx = (hue / 360f) * size.width
                drawCircle(
                    color = Color.White,
                    radius = 11.dp.toPx(),
                    center = Offset(hx, size.height / 2f),
                    style = Stroke(width = 3.dp.toPx())
                )
            }
        }

        // Quick Swatches Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            quickSwatches.forEach { swatchHex ->
                val swatchColor = ThemeTokens.parseColor(swatchHex)
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(swatchColor)
                        .border(
                            width = if (hexInput.equals(swatchHex, true)) 2.5.dp else 1.dp,
                            color = MaterialTheme.colorScheme.onSurface,
                            shape = CircleShape
                        )
                        .clickable { applyExplicitHex(swatchHex) }
                )
            }
        }

        // Current Color Preview + LTR HEX Text Input
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.hsv(hue, saturation, value))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            )
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(
                    value = hexInput,
                    onValueChange = { raw ->
                        hexInput = raw
                        val cleaned = raw.trim().removePrefix("#")
                        if (cleaned.length == 6 && cleaned.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                            applyExplicitHex("#${cleaned.uppercase(Locale.US)}")
                        }
                    },
                    label = { Text(if (isFa) "کد رنگ (HEX)" else "HEX Code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
@Composable
private fun SettingsSection(
    viewModel: TylosViewModel,
    focusUpdateToken: Int = 0,
    onConsumedFocusUpdate: () -> Unit = {}
) {
    val context = LocalContext.current
    val isFa = ContextLocale.of(context).language == "fa"
    val settings by viewModel.settings.collectAsState()
    val proxyTestState by viewModel.proxyTestState.collectAsState()
    val webViewProxyStatus by viewModel.webViewProxyStatus.collectAsState()
    val maxConnections = NetworkModule.MAX_CONNECTIONS_PER_HOST
    val currentLanguage = remember(settings.languageTag) {
        LocaleController.Language.fromTag(settings.languageTag)
    }
    var speedLimitInput by rememberSaveable(settings.globalSpeedLimitBytesPerSec) {
        mutableStateOf(
            if (settings.globalSpeedLimitBytesPerSec > 0L)
                (settings.globalSpeedLimitBytesPerSec / 1024L).toString()
            else ""
        )
    }
    var showRawBackupDialog by rememberSaveable { mutableStateOf(false) }
    var selectedProxyMode by rememberSaveable(settings.nativeProxyMode) { mutableStateOf(settings.nativeProxyMode) }
    var proxyHost by rememberSaveable(settings.nativeProxyHost) { mutableStateOf(settings.nativeProxyHost) }
    var proxyPort by rememberSaveable(settings.nativeProxyPort) {
        mutableStateOf(settings.nativeProxyPort.takeIf { it > 0 }?.toString() ?: "")
    }

    var proxyUsername by rememberSaveable(settings.nativeProxyUsername) { mutableStateOf(settings.nativeProxyUsername) }
    var proxyPassword by remember { mutableStateOf("") }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.onDestinationFolderPicked(uri)
        }
    }

    val safExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportBackupToSafUri(uri)
        }
    }

    val safImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importBackupFromSafUri(uri)
        }
    }
    val locale = ContextLocale.of(context)
    val speedLimitSavedMsg = stringResource(R.string.settings_speed_limit_saved)
    val destinationSummary = remember(settings.defaultDestinationTreeUri) {
        viewModel.resolveDestinationDisplayName(settings.defaultDestinationTreeUri)
            ?: settings.defaultDestinationTreeUri
    }
    val siteProfileCount = remember(settings.siteProfilesJson) {
        SiteProfileCodec.decode(settings.siteProfilesJson).size
    }
    val currentEngine = remember(settings.defaultSearchEngine) {
        BrowserSearchEngine.fromId(settings.defaultSearchEngine)
    }
    var expandedGroup by rememberSaveable { mutableStateOf<String?>("storage") }
    val listState = rememberLazyListState()
    LaunchedEffect(focusUpdateToken) {
        if (focusUpdateToken > 0) {
            expandedGroup = "general"
            delay(80)
            listState.animateScrollToItem(5)
            delay(300)
            listState.animateScrollToItem(5)
            onConsumedFocusUpdate()
        }
    }
    val supportsPublicDownloads = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    val storageSubtitle = destinationSummary ?: if (supportsPublicDownloads) {
        stringResource(R.string.settings_destination_default_public)
    } else {
        stringResource(R.string.archive_destination_private)
    }
    val proxyModeLabel = stringResource(
        when (settings.nativeProxyMode) {
            "SYSTEM" -> R.string.proxy_system
            "HTTP" -> R.string.proxy_http
            "SOCKS5" -> R.string.proxy_socks5
            else -> R.string.proxy_off
        }
    )
    val connLabel = if (settings.defaultConnectionsPerDownload == 0) {
        stringResource(R.string.connections_auto)
    } else {
        stringResource(
            R.string.add_advanced_summary,
            LocaleNumbers.integer(locale).format(settings.defaultConnectionsPerDownload.toLong())
        )
    }
    val networkSubtitle = buildList {
        add("${stringResource(R.string.proxy_title)}: $proxyModeLabel")
        add(connLabel)
        if (siteProfileCount > 0) {
            add(
                stringResource(
                    R.string.settings_profiles_count_short,
                    LocaleNumbers.integer(locale).format(siteProfileCount.toLong())
                )
            )
        }
    }.joinToString(" • ")

    val automationSubtitle = buildList {
        if (settings.smartScheduleEnabled) add(stringResource(R.string.settings_smart_schedule_title))
        if (settings.wifiCapEnabled || settings.cellularCapEnabled) add(stringResource(R.string.settings_data_cap_title))
        if (settings.floatingSpeedWindowEnabled) add(stringResource(R.string.settings_floating_speed_title))
        if (settings.pauseBelowBatteryPercent > 0) add(stringResource(R.string.settings_battery_guard_short))
        if (settings.clipboardMonitorEnabled) add(stringResource(R.string.settings_clipboard_short))
        if (settings.autoCloseOnComplete) add(stringResource(R.string.settings_clean_exit_short))
        if (settings.completionSoundEnabled || settings.completionVibrateEnabled) {
            add(stringResource(R.string.settings_completion_alerts_short))
        }
    }.joinToString(" • ").ifEmpty { stringResource(R.string.settings_group_automation_idle) }
    val torrentEncryptionLabel = stringResource(
        when (settings.torrentEncryptionMode.uppercase(Locale.US)) {
            "FORCE" -> R.string.settings_torrent_encryption_force
            "DISABLED" -> R.string.settings_torrent_encryption_disabled
            else -> R.string.settings_torrent_encryption_prefer
        }
    )
    val torrentSubtitle = buildList {
        add(torrentEncryptionLabel)
        if (settings.torrentWifiOnly) add(stringResource(R.string.settings_wifi_only))
        add(
            stringResource(
                R.string.settings_torrent_max_connections,
                LocaleNumbers.integer(locale).format(settings.torrentMaxConnections.toLong())
            )
        )
    }.joinToString(" • ")

    val languageLabel = stringResource(
        when (currentLanguage) {
            LocaleController.Language.SYSTEM -> R.string.settings_language_system
            LocaleController.Language.ENGLISH -> R.string.settings_language_english
            LocaleController.Language.PERSIAN -> R.string.settings_language_persian
        }
    )
    val generalSubtitle = "$languageLabel • ${currentEngine.label}"

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(16.dp)
    ) {
        item(key = "group_storage") {
            SettingsCategoryAccordion(
                title = stringResource(R.string.settings_group_storage),
                subtitle = storageSubtitle,
                expanded = expandedGroup == "storage",
                onToggle = { expandedGroup = if (expandedGroup == "storage") null else "storage" }
            ) {
                UdmCard {
                    Text(stringResource(R.string.settings_destination_folder), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        text = destinationSummary ?: if (supportsPublicDownloads) {
                            stringResource(R.string.settings_destination_default_public)
                        } else {
                            stringResource(R.string.settings_destination_not_set)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (settings.defaultDestinationTreeUri == null) {
                        if (supportsPublicDownloads) {
                            Text(
                                text = stringResource(R.string.settings_destination_default_public_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        } else if (!settings.safOnboardingDone) {
                            Text(
                                text = stringResource(R.string.settings_destination_private_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                folderPicker.launch(settings.defaultDestinationTreeUri?.let { Uri.parse(it) })
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.height(38.dp)
                        ) {
                            Text(stringResource(R.string.settings_destination_choose))
                        }
                        if (settings.defaultDestinationTreeUri != null) {
                            TextButton(
                                onClick = { viewModel.setDefaultDestination(null) },
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(stringResource(R.string.action_reset))
                            }
                        }
                    }
                }
                SmartOrganizationCard(
                    viewModel = viewModel,
                    settings = settings
                )
            }
        }

        // 2. Network, Proxy & Site Profiles
        item(key = "group_network") {
            SettingsCategoryAccordion(
                title = stringResource(R.string.settings_group_network),
                subtitle = networkSubtitle,
                expanded = expandedGroup == "network",
                onToggle = { expandedGroup = if (expandedGroup == "network") null else "network" }
            ) {
                UdmCard {
                    val proxyFieldShape = RoundedCornerShape(14.dp)
                    fun resolveDraftHostPort(): Pair<String, Int> {
                        val parsed = NativeProxyController.parseEndpoint(proxyHost)
                        if (parsed != null && parsed.port != null) {
                            proxyHost = parsed.host
                            proxyPort = parsed.port.toString()
                            parsed.mode?.let { selectedProxyMode = it.name }
                            return parsed.host to parsed.port
                        }
                        return proxyHost.trim() to (proxyPort.toIntOrNull() ?: 0)
                    }

                    Text(stringResource(R.string.proxy_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("OFF", "SYSTEM", "HTTP", "SOCKS5").forEach { mode ->
                            FilterChip(
                                selected = selectedProxyMode == mode,
                                onClick = {
                                    viewModel.clearProxyTestState()
                                    selectedProxyMode = mode
                                    if (mode == "OFF" || mode == "SYSTEM") {
                                        viewModel.saveNativeProxy(mode, proxyHost, proxyPort.toIntOrNull() ?: 0, proxyUsername, proxyPassword)
                                        proxyPassword = ""
                                    }
                                },
                                label = {
                                    Text(
                                        stringResource(
                                            when (mode) {
                                                "SYSTEM" -> R.string.proxy_system
                                                "HTTP" -> R.string.proxy_http
                                                "SOCKS5" -> R.string.proxy_socks5
                                                else -> R.string.proxy_off
                                            }
                                        )
                                    )
                                }
                            )
                        }
                    }
                    if (selectedProxyMode == "HTTP" || selectedProxyMode == "SOCKS5") {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = proxyHost,
                                    onValueChange = { incoming ->
                                        val isPaste = incoming.length - proxyHost.length > 1
                                        val parsed = if (isPaste) NativeProxyController.parseEndpoint(incoming) else null
                                        if (parsed != null) {
                                            proxyHost = parsed.host
                                            parsed.port?.let { proxyPort = it.toString() }
                                            parsed.mode?.let { selectedProxyMode = it.name }
                                        } else {
                                            proxyHost = incoming.trim()
                                        }
                                        viewModel.clearProxyTestState()
                                    },
                                    label = { Text(stringResource(R.string.proxy_host), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    shape = proxyFieldShape,
                                    singleLine = true,
                                    modifier = Modifier.weight(0.66f)
                                )
                                OutlinedTextField(
                                    value = proxyPort,
                                    onValueChange = { incoming ->
                                        val isPaste = incoming.length - proxyPort.length > 1
                                        val parsed = if (isPaste) NativeProxyController.parseEndpoint(incoming) else null
                                        if (parsed != null && parsed.port != null) {
                                            if (proxyHost.isBlank()) proxyHost = parsed.host
                                            proxyPort = parsed.port.toString()
                                            parsed.mode?.let { selectedProxyMode = it.name }
                                        } else {
                                            proxyPort = incoming.filter(Char::isDigit).take(5)
                                        }
                                        viewModel.clearProxyTestState()
                                    },
                                    label = { Text(stringResource(R.string.proxy_port), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    shape = proxyFieldShape,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(0.34f)
                                )
                            }
                            OutlinedTextField(
                                value = proxyUsername,
                                onValueChange = {
                                    proxyUsername = it.take(256)
                                    viewModel.clearProxyTestState()
                                },
                                label = { Text(stringResource(R.string.proxy_username), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                shape = proxyFieldShape,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = proxyPassword,
                                onValueChange = {
                                    proxyPassword = it
                                    viewModel.clearProxyTestState()
                                },
                                label = { Text(stringResource(R.string.proxy_password_label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                supportingText = if (settings.nativeProxySecretBlob != null && proxyPassword.isEmpty()) {
                                    { Text(stringResource(R.string.proxy_password_saved_hint)) }
                                } else {
                                    null
                                },
                                shape = proxyFieldShape,
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = {
                                    val (resolvedHost, resolvedPort) = resolveDraftHostPort()
                                    if (viewModel.saveNativeProxy(
                                            selectedProxyMode,
                                            resolvedHost,
                                            resolvedPort,
                                            proxyUsername,
                                            proxyPassword
                                        )
                                    ) {
                                        proxyPassword = ""
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.action_save))
                            }
                            OutlinedButton(
                                onClick = {
                                    val (resolvedHost, resolvedPort) = resolveDraftHostPort()
                                    viewModel.testNativeProxy(
                                        mode = selectedProxyMode,
                                        host = resolvedHost,
                                        port = resolvedPort,
                                        username = proxyUsername,
                                        password = proxyPassword
                                    )
                                },
                                enabled = proxyTestState !is ProxyTestUiState.Testing,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (proxyTestState is ProxyTestUiState.Testing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.proxy_testing), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                } else {
                                    Text(stringResource(R.string.proxy_action_test), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        if (selectedProxyMode != settings.nativeProxyMode && proxyTestState !is ProxyTestUiState.Error) {
                            Text(
                                text = stringResource(R.string.proxy_unsaved_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else if (selectedProxyMode == "SYSTEM") {
                        OutlinedButton(
                            onClick = {
                                viewModel.testNativeProxy(
                                    mode = "SYSTEM",
                                    host = "",
                                    port = 0,
                                    username = "",
                                    password = ""
                                )
                            },
                            enabled = proxyTestState !is ProxyTestUiState.Testing,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (proxyTestState is ProxyTestUiState.Testing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.proxy_testing))
                            } else {
                                Text(stringResource(R.string.proxy_action_test))
                            }
                        }
                    }

                    if (selectedProxyMode != "OFF") {
                        when (val state = proxyTestState) {
                            is ProxyTestUiState.Success -> {
                                val msText = LocaleNumbers.integer(locale).format(state.latencyMs)
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = stringResource(R.string.proxy_test_success, msText),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                    )
                                }
                            }
                            is ProxyTestUiState.Error -> {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = state.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                    )
                                }
                            }
                            else -> Unit
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = stringResource(R.string.proxy_apply_to_browser),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = stringResource(R.string.proxy_apply_to_browser_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.nativeProxyApplyToBrowser,
                                onCheckedChange = { viewModel.setNativeProxyApplyToBrowser(it) }
                            )
                        }

                        if (settings.nativeProxyApplyToBrowser) {
                            if (selectedProxyMode == "SOCKS5" &&
                                (proxyUsername.isNotBlank() || webViewProxyStatus == WebViewProxyStatus.SOCKS5_AUTH_UNSUPPORTED)
                            ) {
                                Text(
                                    text = stringResource(R.string.proxy_webview_socks5_auth_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            } else if ((selectedProxyMode == "HTTP" || selectedProxyMode == "SOCKS5") &&
                                webViewProxyStatus == WebViewProxyStatus.FEATURE_UNSUPPORTED
                            ) {
                                Text(
                                    text = stringResource(R.string.proxy_webview_unsupported_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }
                    }
                }

                UdmCard {
                    Text(stringResource(R.string.settings_network_engine), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_wifi_only))
                        Switch(checked = settings.wifiOnlyEnabled, onCheckedChange = { viewModel.setWifiOnly(it) })
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_allow_http))
                        Switch(checked = settings.allowInsecureHttp, onCheckedChange = { viewModel.setAllowInsecureHttp(it) })
                    }

                    Text("${stringResource(R.string.settings_max_concurrent)}: ${settings.maxConcurrentDownloads}")
                    Slider(
                        value = settings.maxConcurrentDownloads.toFloat(),
                        onValueChange = { viewModel.setMaxConcurrent(it.toInt()) },
                        valueRange = 1f..8f,
                        steps = 6
                    )

                    val clampedConnections = settings.defaultConnectionsPerDownload.coerceIn(0, maxConnections)
                    Text("${stringResource(R.string.settings_default_connections)}: ${if (clampedConnections == 0) stringResource(R.string.connections_auto) else clampedConnections}")
                    Slider(
                        value = clampedConnections.toFloat(),
                        onValueChange = { viewModel.setDefaultConnections(it.toInt()) },
                        valueRange = 0f..maxConnections.toFloat(),
                        steps = (maxConnections - 1).coerceAtLeast(0)
                    )

                    Text(stringResource(R.string.settings_retry_attempts), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0, 3, 5, 10, 20, -1).forEach { attempts ->
                            FilterChip(
                                selected = settings.retryMaxAttempts == attempts,
                                onClick = { viewModel.setRetryMaxAttempts(attempts) },
                                label = {
                                    val text = when (attempts) {
                                        0 -> stringResource(R.string.settings_retry_off)
                                        -1 -> stringResource(R.string.settings_retry_unlimited)
                                        else -> stringResource(R.string.settings_retry_attempt_count, attempts)
                                    }
                                    Text(text)
                                }
                            )
                        }
                    }
                    Text(stringResource(R.string.settings_retry_backoff), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(3, 5, 10, 15, 30).forEach { seconds ->
                            FilterChip(
                                selected = settings.retryBackoffBaseSeconds == seconds,
                                onClick = { viewModel.setRetryBackoffBaseSeconds(seconds) },
                                label = { Text(stringResource(R.string.settings_retry_seconds, seconds)) }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        CompactSettingsInput(
                            value = speedLimitInput,
                            onValueChange = { speedLimitInput = it.filter { c -> c.isDigit() } },
                            label = stringResource(R.string.settings_global_speed_limit),
                            placeholder = "0",
                            ltr = true,
                            keyboardType = KeyboardType.Number,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                viewModel.setGlobalSpeedLimitKbps(speedLimitInput.toLongOrNull() ?: 0L)
                                viewModel.showBanner(speedLimitSavedMsg)
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Text(stringResource(R.string.action_save))
                        }
                    }
                }
                SiteProfilesCard(viewModel, settings)
            }
        }
        // 3. Automation, Schedule & Limits
        item(key = "group_automation") {
            SettingsCategoryAccordion(
                title = stringResource(R.string.settings_group_automation),
                subtitle = automationSubtitle,
                expanded = expandedGroup == "automation",
                onToggle = { expandedGroup = if (expandedGroup == "automation") null else "automation" }
            ) {
                UdmCard {
                    Text(
                        text = stringResource(R.string.settings_smart_guards_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (settings.pauseBelowBatteryPercent == 0) stringResource(R.string.settings_battery_guard_off)
                        else stringResource(R.string.settings_battery_guard_threshold, settings.pauseBelowBatteryPercent),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Slider(
                        value = settings.pauseBelowBatteryPercent.toFloat().coerceIn(0f, 50f),
                        onValueChange = { viewModel.setPauseBelowBatteryPercent(it.toInt()) },
                        valueRange = 0f..50f,
                        steps = 49
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.settings_clipboard_monitor),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        )
                        Switch(
                            checked = settings.clipboardMonitorEnabled,
                            onCheckedChange = { viewModel.setClipboardMonitor(it) }
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_clean_exit_title),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(R.string.settings_clean_exit_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.autoCloseOnComplete,
                            onCheckedChange = { viewModel.setAutoCloseOnComplete(it) }
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_completion_sound_title),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(R.string.settings_completion_sound_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.completionSoundEnabled,
                            onCheckedChange = { viewModel.setCompletionSoundEnabled(it) }
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_completion_vibrate_title),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(R.string.settings_completion_vibrate_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.completionVibrateEnabled,
                            onCheckedChange = { viewModel.setCompletionVibrateEnabled(it) }
                        )
                    }
                }
                DataCapCard(
                    viewModel = viewModel,
                    settings = settings
                )
                SmartScheduleCard(
                    viewModel = viewModel,
                    settings = settings
                )
                FloatingSpeedCard(
                    viewModel = viewModel,
                    settings = settings
                )
            }
        }

        // 4. Torrent & Magnet
        item(key = "group_torrent") {
            SettingsCategoryAccordion(
                title = stringResource(R.string.settings_group_torrent),
                subtitle = torrentSubtitle,
                expanded = expandedGroup == "torrent",
                onToggle = { expandedGroup = if (expandedGroup == "torrent") null else "torrent" }
            ) {
                TorrentSettingsCard(
                    viewModel = viewModel,
                    settings = settings
                )
            }
        }

        // 5. General, Backup & Diagnostics
        item(key = "group_general") {
            SettingsCategoryAccordion(
                title = stringResource(R.string.settings_group_general),
                subtitle = generalSubtitle,
                expanded = expandedGroup == "general",
                onToggle = { expandedGroup = if (expandedGroup == "general") null else "general" }
            ) {
                UdmCard {
                    Text(
                        text = stringResource(R.string.settings_language_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.settings_language_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = currentLanguage == LocaleController.Language.SYSTEM,
                            onClick = { viewModel.setLanguage(LocaleController.Language.SYSTEM) },
                            label = { Text(stringResource(R.string.settings_language_system)) }
                        )
                        FilterChip(
                            selected = currentLanguage == LocaleController.Language.ENGLISH,
                            onClick = { viewModel.setLanguage(LocaleController.Language.ENGLISH) },
                            label = { Text(stringResource(R.string.settings_language_english)) }
                        )
                        FilterChip(
                            selected = currentLanguage == LocaleController.Language.PERSIAN,
                            onClick = { viewModel.setLanguage(LocaleController.Language.PERSIAN) },
                            label = { Text(stringResource(R.string.settings_language_persian)) }
                        )
                    }

                    Spacer(Modifier.height(4.dp))

                    Text(
                        text = stringResource(R.string.settings_calendar_title),
                        style = MaterialTheme.typography.labelLarge
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = settings.calendarSystem == CalendarSystem.AUTO,
                            onClick = { viewModel.setCalendarSystem(CalendarSystem.AUTO) },
                            label = { Text(stringResource(R.string.settings_calendar_auto)) }
                        )
                        FilterChip(
                            selected = settings.calendarSystem == CalendarSystem.GREGORIAN,
                            onClick = { viewModel.setCalendarSystem(CalendarSystem.GREGORIAN) },
                            label = { Text(stringResource(R.string.settings_calendar_gregorian)) }
                        )
                        FilterChip(
                            selected = settings.calendarSystem == CalendarSystem.JALALI,
                            onClick = { viewModel.setCalendarSystem(CalendarSystem.JALALI) },
                            label = { Text(stringResource(R.string.settings_calendar_jalali)) }
                        )
                    }
                }

                UdmCard {
                    Text(
                        text = stringResource(R.string.settings_default_search_engine),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BrowserSearchEngine.entries.forEach { engine ->
                            FilterChip(
                                selected = currentEngine == engine,
                                onClick = { viewModel.setDefaultSearchEngine(engine.name) },
                                label = { Text(engine.label) }
                            )
                        }
                    }
                }

                UdmCard {
                    Text(stringResource(R.string.settings_duplicate_policy), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DuplicatePolicy.entries.forEach { policy ->
                            val policyLabel = stringResource(
                                when (policy) {
                                    DuplicatePolicy.SUFFIX -> R.string.settings_duplicate_option_suffix
                                    DuplicatePolicy.OVERWRITE -> R.string.settings_duplicate_option_overwrite
                                    DuplicatePolicy.SKIP -> R.string.settings_duplicate_option_skip
                                }
                            )
                            FilterChip(
                                selected = settings.duplicateFilePolicy == policy,
                                onClick = { viewModel.setDuplicatePolicy(policy) },
                                label = { Text(policyLabel) }
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.settings_backup_restore),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.backup_security_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.backup_include_query_params),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = settings.exportIncludeFullUrls,
                            onCheckedChange = { viewModel.setExportIncludeFullUrls(it) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                                safExportLauncher.launch("tylos-backup-$stamp.json")
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.backup_export_saf))
                        }
                        OutlinedButton(
                            onClick = {
                                safImportLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.backup_import_saf))
                        }
                    }

                    TextButton(
                        onClick = { showRawBackupDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.backup_paste_json))
                    }
                }
                BatteryReliabilityCard()
                OemGuidanceCard()
                DiagnosticsCard(settings = settings)
                AboutCard(viewModel = viewModel)
            }
        }
        item(key = "settings_bottom_anchor") {
            Spacer(Modifier.height(1.dp))
        }
    }

    if (showRawBackupDialog) {
        var backupJson by remember { mutableStateOf("") }
        LaunchedEffect(settings.exportIncludeFullUrls) {
            backupJson = viewModel.buildExportJson(settings.exportIncludeFullUrls)
        }

        AlertDialog(
            onDismissRequest = { showRawBackupDialog = false },
            title = { Text(stringResource(R.string.settings_backup_restore)) },
            text = {
                OutlinedTextField(
                    value = backupJson,
                    onValueChange = { backupJson = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.importBackupJson(backupJson)
                    showRawBackupDialog = false
                }) {
                    Text(stringResource(R.string.action_import))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRawBackupDialog = false }) {
                    Text(stringResource(R.string.common_close))
                }
            }
        )
    }
}
@Composable
private fun SettingsCategoryAccordion(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val isLightTheme = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val lightShadowTint = Color(0xFF0F172A).copy(alpha = 0.08f)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "settingsGroupChevron"
    )
    val railColor = if (expanded) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)
    }
    val borderColor = if (expanded) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.42f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.48f)
    }
    val accordionShape = RoundedCornerShape(TylosTheme.tokens.cardCornerRadius)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(
            onClick = onToggle,
            shape = accordionShape,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            border = BorderStroke(1.dp, borderColor),
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isLightTheme) {
                        Modifier.shadow(
                            elevation = 1.5.dp,
                            shape = accordionShape,
                            clip = false,
                            ambientColor = lightShadowTint,
                            spotColor = lightShadowTint
                        )
                    } else {
                        Modifier
                    }
                )
                .clip(accordionShape)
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
                            color = railColor,
                            topLeft = Offset(railLeft, 0f),
                            size = Size(railWidth, size.height)
                        )
                    }
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (expanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.13f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(19.dp)
                            .rotate(chevronRotation)
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content
            )
        }
    }
}
@EntryPoint
@InstallIn(SingletonComponent::class)
interface HardeningEntryPoint {
    fun hostCoordinator(): HostCoordinator
}

private enum class OemVendor(val titleRes: Int, val bodyRes: Int) {
    XIAOMI(R.string.oem_guidance_xiaomi_title, R.string.oem_guidance_xiaomi_body),
    SAMSUNG(R.string.oem_guidance_samsung_title, R.string.oem_guidance_samsung_body),
    OPPO_REALME(R.string.oem_guidance_oppo_title, R.string.oem_guidance_oppo_body),
    VIVO(R.string.oem_guidance_vivo_title, R.string.oem_guidance_vivo_body),
    HUAWEI(R.string.oem_guidance_huawei_title, R.string.oem_guidance_huawei_body),
    GENERIC(R.string.oem_guidance_generic_title, R.string.oem_guidance_generic_body);

    companion object {
        fun detect(manufacturer: String = Build.MANUFACTURER): OemVendor {
            return when (manufacturer.lowercase(Locale.US).trim()) {
                "xiaomi", "redmi", "poco" -> XIAOMI
                "samsung" -> SAMSUNG
                "oppo", "realme", "oneplus" -> OPPO_REALME
                "vivo", "iqoo" -> VIVO
                "huawei", "honor" -> HUAWEI
                else -> GENERIC
            }
        }
    }
}

@Composable
private fun BatteryReliabilityCard() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isIgnoring by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoring = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.battery_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            AssistChip(
                onClick = {},
                enabled = false,
                label = {
                    Text(
                        stringResource(
                            if (isIgnoring) R.string.battery_badge_ok
                            else R.string.battery_badge_action
                        )
                    )
                }
            )
        }
        Text(
            text = stringResource(
                if (isIgnoring) R.string.battery_status_unrestricted
                else R.string.battery_status_restricted
            ),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = stringResource(R.string.battery_explainer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!isIgnoring) {
            Button(
                onClick = { openBatteryOptimizationSettings(context) },
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(stringResource(R.string.battery_open_settings))
            }
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun openBatteryOptimizationSettings(context: Context) {
    val primary = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
    }
    val target = if (primary.resolveActivity(context.packageManager) != null) primary else fallback
    runCatching { context.startActivity(target) }
        .onFailure { runCatching { context.startActivity(fallback) } }
}

@Composable
private fun OemGuidanceCard() {
    val context = LocalContext.current
    val vendor = remember { OemVendor.detect() }

    UdmCard {
        Text(
            text = stringResource(R.string.oem_guidance_header),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(vendor.titleRes),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = stringResource(vendor.bodyRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedButton(
            onClick = {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                runCatching { context.startActivity(intent) }
            },
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Text(stringResource(R.string.oem_open_app_settings))
        }
    }
}

@Composable
private fun DiagnosticsCard(settings: com.udm.data.AppSettings) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val hostCoordinator = remember {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            HardeningEntryPoint::class.java
        ).hostCoordinator()
    }

    var refreshTick by remember { mutableIntStateOf(0) }
    val activeHost = remember(refreshTick) { hostCoordinator.activeHost() }
    val storageStats = remember(refreshTick) {
        runCatching {
            val statFs = StatFs(context.filesDir.absolutePath)
            statFs.availableBytes to statFs.totalBytes
        }.getOrDefault(0L to 0L)
    }

    val remainingQuotaMinutes: Long? = remember(
        settings.advisoryDataSyncMillisToday,
        settings.advisoryDataSyncWindowStart
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            null
        } else {
            val now = System.currentTimeMillis()
            val windowExpired = settings.advisoryDataSyncWindowStart <= 0L ||
                    (now - settings.advisoryDataSyncWindowStart >= DataSyncQuotaAdvisor.WINDOW_MS)
            val usedMs = if (windowExpired) 0L else settings.advisoryDataSyncMillisToday
            ((DataSyncQuotaAdvisor.ADVISORY_LIMIT_MS - usedMs).coerceAtLeast(0L)) / 60_000L
        }
    }

    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.diagnostics_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            IconButton(
                onClick = { refreshTick++ },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        val hostLabel = when (activeHost) {
            ExecutionHost.USER_INITIATED_JOB -> stringResource(R.string.diagnostics_host_uidt)
            ExecutionHost.FOREGROUND_SERVICE -> stringResource(R.string.diagnostics_host_fgs)
            ExecutionHost.WORKER -> stringResource(R.string.diagnostics_host_worker)
            ExecutionHost.NONE -> stringResource(R.string.diagnostics_host_idle)
        }

        DiagnosticInfoRow(
            label = stringResource(R.string.diagnostics_host_type),
            value = hostLabel
        )
        DiagnosticInfoRow(
            label = stringResource(R.string.diagnostics_quota_estimate),
            value = remainingQuotaMinutes?.let {
                stringResource(R.string.diagnostics_quota_value, BidiText.ltr(it.toString()))
            } ?: stringResource(R.string.diagnostics_quota_unknown)
        )
        DiagnosticInfoRow(
            label = stringResource(R.string.diagnostics_storage_free),
            value = ByteFormat.format(storageStats.first, locale)
        )
        DiagnosticInfoRow(
            label = stringResource(R.string.diagnostics_storage_total),
            value = ByteFormat.format(storageStats.second, locale)
        )
        DiagnosticInfoRow(
            label = stringResource(R.string.diagnostics_android_version),
            value = BidiText.ltr("${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        )
        DiagnosticInfoRow(
            label = stringResource(R.string.diagnostics_manufacturer),
            value = BidiText.auto(Build.MANUFACTURER)
        )
    }
}

@Composable
private fun DiagnosticInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
    }
}
@Composable
private fun AboutCard(viewModel: TylosViewModel) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val updateState by viewModel.appUpdateState.collectAsState()
    val versionName = remember {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                ).versionName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }
        }.getOrNull().orEmpty()
    }

    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.about_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.about_version, BidiText.ltr(versionName)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
            OutlinedButton(
                onClick = { viewModel.checkForAppUpdate() },
                enabled = updateState !is AppUpdateUiState.Checking,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier.height(34.dp)
            ) {
                if (updateState is AppUpdateUiState.Checking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.update_checking),
                        style = MaterialTheme.typography.labelMedium
                    )
                } else {
                    Text(
                        text = stringResource(R.string.update_check_action),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        when (val st = updateState) {
            is AppUpdateUiState.UpToDate -> {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.update_up_to_date, BidiText.ltr(st.currentVersion)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }
            is AppUpdateUiState.Available -> {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val sizeSuffix = if (st.apkSizeBytes > 0L) {
                            " • ${ByteFormat.format(st.apkSizeBytes, locale)}"
                        } else ""
                        Text(
                            text = "${stringResource(R.string.update_available_title, BidiText.ltr(st.latestVersion))}$sizeSuffix",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (st.releaseNotes.isNotBlank()) {
                            Text(
                                text = st.releaseNotes,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 5,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (!st.apkUrl.isNullOrBlank()) {
                                Button(
                                    onClick = { viewModel.downloadAppUpdate(st.apkUrl, st.apkFileName) },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(36.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.update_download_action),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(st.releasePageUrl))
                                        )
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.update_open_github),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }
            }
            is AppUpdateUiState.Error -> {
                Text(
                    text = st.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            else -> Unit
        }
        Text(
            text = stringResource(R.string.about_privacy_header),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(R.string.about_privacy_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = stringResource(R.string.about_app_license_header),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(R.string.about_app_license_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = stringResource(R.string.about_licenses_header),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(R.string.about_license_vazirmatn),
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = stringResource(R.string.about_license_okhttp),
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = stringResource(R.string.about_license_androidx),
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = stringResource(R.string.about_license_libtorrent),
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = stringResource(R.string.about_license_commons_compress),
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = stringResource(R.string.about_license_xz),
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = stringResource(R.string.about_license_hilt),
            style = MaterialTheme.typography.bodySmall
        )
    }
}
@Composable
private fun SmartOrganizationCard(
    viewModel: TylosViewModel,
    settings: com.udm.data.AppSettings
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val savedMsg = stringResource(R.string.settings_auto_rename_saved)
    var patternInput by rememberSaveable(settings.autoRenamePattern) {
        mutableStateOf(settings.autoRenamePattern)
    }
    val previewName = remember(
        patternInput,
        settings.autoRenameCounter,
        settings.calendarSystem,
        locale
    ) {
        viewModel.previewAutoRenamePattern(patternInput)
    }
    val tokens = remember { listOf("{name}", "{date}", "{host}", "{seq}", "{category}") }

    UdmCard {
        Text(
            text = stringResource(R.string.settings_smart_organization),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold
        )

        // Automatic Category Folder Routing
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = stringResource(R.string.settings_folder_routing_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(R.string.settings_folder_routing_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.folderRoutingEnabled,
                onCheckedChange = { viewModel.setFolderRoutingEnabled(it) }
            )
        }
        if (settings.folderRoutingEnabled) {
            Text(
                text = stringResource(
                    R.string.settings_folder_routing_preview,
                    BidiText.ltr(CategoryFolderRouter.allFolderNames().joinToString(" • "))
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        // Optional Related Downloads Grouping (default OFF)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = stringResource(R.string.settings_group_related_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(R.string.settings_group_related_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.groupRelatedDownloads,
                onCheckedChange = { viewModel.setGroupRelatedDownloads(it) }
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        // Extract filenames from URL query parameters
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.settings_auto_rename_extract_params),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            Switch(
                checked = settings.autoRenameExtractUrlParams,
                onCheckedChange = { viewModel.setAutoRenameExtractUrlParams(it) }
            )
        }

        // Smart Auto-Renaming pattern toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = stringResource(R.string.settings_auto_rename_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(R.string.settings_auto_rename_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.autoRenameEnabled,
                onCheckedChange = { viewModel.setAutoRenameEnabled(it) }
            )
        }

        if (settings.autoRenameEnabled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                tokens.forEach { token ->
                    AssistChip(
                        onClick = {
                            patternInput = if (patternInput.isBlank()) token else "${patternInput}_$token"
                        },
                        label = { Text(BidiText.ltr(token)) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        value = patternInput,
                        onValueChange = { patternInput = it },
                        label = {
                            Text(
                                text = stringResource(R.string.settings_auto_rename_pattern_label),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        shape = RoundedCornerShape(14.dp),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Button(onClick = {
                    viewModel.setAutoRenamePattern(patternInput)
                    viewModel.showBanner(savedMsg)
                }) {
                    Text(stringResource(R.string.action_save))
                }
            }

            Text(
                text = stringResource(R.string.settings_auto_rename_preview, BidiText.ltr(previewName)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        R.string.settings_auto_rename_counter,
                        LocaleNumbers.integer(locale).format(settings.autoRenameCounter.toLong())
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = { viewModel.resetAutoRenameCounter() }) {
                    Text(stringResource(R.string.settings_auto_rename_reset_counter))
                }
            }
        }
    }
}

@Composable
private fun DataCapCard(
    viewModel: TylosViewModel,
    settings: com.udm.data.AppSettings
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val usage by viewModel.quotaUsage.collectAsState()
    val savedMsg = stringResource(R.string.data_cap_saved)

    UdmCard {
        Text(
            text = stringResource(R.string.settings_data_cap_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(R.string.settings_data_cap_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        DataCapNetworkBlock(
            title = stringResource(R.string.settings_data_cap_wifi_title),
            enabled = settings.wifiCapEnabled,
            capBytes = settings.wifiCapBytes,
            usedBytes = usage.wifiUsedBytes,
            presetsMb = listOf(1024L, 5120L, 10240L, 20480L),
            locale = locale,
            onToggle = { viewModel.setWifiCapEnabled(it) },
            onSaveMb = { mb ->
                viewModel.setWifiCapMb(mb)
                viewModel.showBanner(savedMsg)
            },
            onResetUsed = { viewModel.resetWifiUsed() }
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        DataCapNetworkBlock(
            title = stringResource(R.string.settings_data_cap_cellular_title),
            enabled = settings.cellularCapEnabled,
            capBytes = settings.cellularCapBytes,
            usedBytes = usage.cellularUsedBytes,
            presetsMb = listOf(250L, 500L, 1024L, 2048L),
            locale = locale,
            onToggle = { viewModel.setCellularCapEnabled(it) },
            onSaveMb = { mb ->
                viewModel.setCellularCapMb(mb)
                viewModel.showBanner(savedMsg)
            },
            onResetUsed = { viewModel.resetCellularUsed() }
        )
    }
}

@Composable
private fun DataCapNetworkBlock(
    title: String,
    enabled: Boolean,
    capBytes: Long,
    usedBytes: Long,
    presetsMb: List<Long>,
    locale: Locale,
    onToggle: (Boolean) -> Unit,
    onSaveMb: (Long) -> Unit,
    onResetUsed: () -> Unit
) {
    val capMb = (capBytes / (1024L * 1024L)).coerceAtLeast(0L)
    var mbInput by rememberSaveable(capBytes) {
        mutableStateOf(if (capMb > 0L) capMb.toString() else "")
    }
    val fraction = if (capBytes > 0L) {
        (usedBytes.toFloat() / capBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val reached = enabled && capBytes > 0L && usedBytes >= capBytes

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Switch(checked = enabled, onCheckedChange = onToggle)
        }

        if (enabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = ByteFormat.formatProgress(usedBytes, capBytes.takeIf { it > 0L }, locale),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (reached) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (reached) FontWeight.Bold else FontWeight.Normal
                )
                TextButton(onClick = onResetUsed) {
                    Text(stringResource(R.string.data_cap_reset_usage))
                }
            }

            LinearProgressIndicator(
                progress = { fraction },
                color = if (reached) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presetsMb.forEach { preset ->
                    val label = ByteFormat.format(preset * 1024L * 1024L, locale)
                    FilterChip(
                        selected = capMb == preset,
                        onClick = {
                            mbInput = preset.toString()
                            onSaveMb(preset)
                        },
                        label = { Text(label) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        value = mbInput,
                        onValueChange = { mbInput = it.filter { c -> c.isDigit() } },
                        label = {
                            Text(
                                text = stringResource(R.string.data_cap_limit_mb_label),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Button(onClick = { onSaveMb(mbInput.toLongOrNull() ?: 0L) }) {
                    Text(stringResource(R.string.action_save))
                }
            }
        }
    }
}
@Composable
private fun SmartScheduleCard(
    viewModel: TylosViewModel,
    settings: com.udm.data.AppSettings
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val locale = ContextLocale.of(context)

    var canExactAlarm by remember { mutableStateOf(viewModel.canScheduleExactAlarms()) }
    val isWindowOpenNow = remember(
        settings.smartScheduleEnabled,
        settings.smartScheduleStartHour,
        settings.smartScheduleStartMinute,
        settings.smartScheduleEndHour,
        settings.smartScheduleEndMinute
    ) {
        viewModel.isWithinSmartScheduleNow(settings)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canExactAlarm = viewModel.canScheduleExactAlarms()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun formatHm(h: Int, m: Int): String = BidiText.ltr(
        "${LocaleNumbers.padded(locale, h, 2)}:${LocaleNumbers.padded(locale, m, 2)}"
    )

    val startLabel = formatHm(settings.smartScheduleStartHour, settings.smartScheduleStartMinute)
    val endLabel = formatHm(settings.smartScheduleEndHour, settings.smartScheduleEndMinute)
    val presets = remember {
        listOf(
            Triple(2, 0, 7 to 0),
            Triple(1, 0, 6 to 0),
            Triple(2, 0, 8 to 0),
            Triple(23, 0, 7 to 0)
        )
    }

    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = stringResource(R.string.settings_smart_schedule_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.settings_smart_schedule_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.smartScheduleEnabled,
                onCheckedChange = { viewModel.setSmartScheduleEnabled(it) }
            )
        }

        if (settings.smartScheduleEnabled) {
            Text(
                text = if (isWindowOpenNow) {
                    stringResource(R.string.settings_smart_schedule_status_open, startLabel, endLabel)
                } else {
                    stringResource(R.string.settings_smart_schedule_status_waiting, startLabel, endLabel)
                },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (isWindowOpenNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        android.app.TimePickerDialog(
                            context,
                            { _, h, m ->
                                viewModel.setSmartScheduleWindow(
                                    startHour = h,
                                    startMinute = m,
                                    endHour = settings.smartScheduleEndHour,
                                    endMinute = settings.smartScheduleEndMinute
                                )
                            },
                            settings.smartScheduleStartHour,
                            settings.smartScheduleStartMinute,
                            true
                        ).show()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("${stringResource(R.string.settings_smart_schedule_start_time)}: $startLabel")
                }

                OutlinedButton(
                    onClick = {
                        android.app.TimePickerDialog(
                            context,
                            { _, h, m ->
                                viewModel.setSmartScheduleWindow(
                                    startHour = settings.smartScheduleStartHour,
                                    startMinute = settings.smartScheduleStartMinute,
                                    endHour = h,
                                    endMinute = m
                                )
                            },
                            settings.smartScheduleEndHour,
                            settings.smartScheduleEndMinute,
                            true
                        ).show()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("${stringResource(R.string.settings_smart_schedule_end_time)}: $endLabel")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presets.forEach { (sh, sm, endPair) ->
                    val (eh, em) = endPair
                    val selected = settings.smartScheduleStartHour == sh &&
                            settings.smartScheduleStartMinute == sm &&
                            settings.smartScheduleEndHour == eh &&
                            settings.smartScheduleEndMinute == em
                    FilterChip(
                        selected = selected,
                        onClick = { viewModel.setSmartScheduleWindow(sh, sm, eh, em) },
                        label = { Text("${formatHm(sh, sm)}–${formatHm(eh, em)}") }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = stringResource(R.string.settings_smart_schedule_stop_after_queue),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = stringResource(R.string.settings_smart_schedule_stop_after_queue_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.smartScheduleStopAfterQueue,
                    onCheckedChange = { viewModel.setSmartScheduleStopAfterQueue(it) }
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !canExactAlarm) {
                Text(
                    text = stringResource(R.string.settings_smart_schedule_exact_alarm_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                OutlinedButton(
                    onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                        }
                        runCatching { context.startActivity(intent) }
                            .onFailure {
                                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
                                runCatching { context.startActivity(fallback) }
                            }
                    }
                ) {
                    Text(stringResource(R.string.settings_smart_schedule_exact_alarm_cta))
                }
            }
        }
    }
}
@Composable
private fun FloatingSpeedCard(
    viewModel: TylosViewModel,
    settings: com.udm.data.AppSettings
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var canOverlay by remember { mutableStateOf(viewModel.canDrawOverlays()) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = viewModel.canDrawOverlays()
                canOverlay = granted
                if (!granted && settings.floatingSpeedWindowEnabled) {
                    viewModel.setFloatingSpeedWindowEnabled(false)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { runCatching { context.startActivity(fallback) } }
    }

    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = stringResource(R.string.settings_floating_speed_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.settings_floating_speed_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.floatingSpeedWindowEnabled && canOverlay,
                onCheckedChange = { wantEnabled ->
                    if (!wantEnabled) {
                        viewModel.setFloatingSpeedWindowEnabled(false)
                    } else if (viewModel.canDrawOverlays()) {
                        viewModel.setFloatingSpeedWindowEnabled(true)
                    } else {
                        openOverlayPermissionSettings()
                    }
                }
            )
        }

        if (!canOverlay) {
            Text(
                text = stringResource(R.string.settings_floating_speed_permission_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
            OutlinedButton(onClick = { openOverlayPermissionSettings() }) {
                Text(stringResource(R.string.settings_floating_speed_permission_cta))
            }
        } else if (settings.floatingSpeedWindowEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_floating_speed_only_active),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Switch(
                    checked = settings.floatingSpeedOnlyWhenActive,
                    onCheckedChange = { viewModel.setFloatingSpeedOnlyWhenActive(it) }
                )
            }

            TextButton(onClick = { viewModel.resetFloatingSpeedPosition() }) {
                Text(stringResource(R.string.settings_floating_speed_reset_pos))
            }
        }
    }
}

@Composable
private fun TorrentSettingsCard(
    viewModel: TylosViewModel,
    settings: com.udm.data.AppSettings
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val savedMsg = stringResource(R.string.settings_torrent_saved)

    var dlLimitInput by rememberSaveable(settings.torrentDownloadSpeedLimitBytesPerSec) {
        mutableStateOf(
            if (settings.torrentDownloadSpeedLimitBytesPerSec > 0L)
                (settings.torrentDownloadSpeedLimitBytesPerSec / 1024L).toString()
            else ""
        )
    }
    var ulLimitInput by rememberSaveable(settings.torrentUploadSpeedLimitBytesPerSec) {
        mutableStateOf(
            if (settings.torrentUploadSpeedLimitBytesPerSec > 0L)
                (settings.torrentUploadSpeedLimitBytesPerSec / 1024L).toString()
            else ""
        )
    }

    UdmCard {
        Text(
            text = stringResource(R.string.settings_torrent_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(R.string.settings_torrent_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = stringResource(R.string.settings_torrent_stop_seeding),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(R.string.settings_torrent_stop_seeding_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.torrentStopSeedingOnComplete,
                onCheckedChange = { viewModel.setTorrentStopSeedingOnComplete(it) }
            )
        }

        if (!settings.torrentStopSeedingOnComplete) {
            val ratioLabel = if (settings.torrentShareRatioLimit <= 0f) {
                stringResource(R.string.torrent_option_share_ratio_unlimited)
            } else {
                BidiText.ltr("%.1fx".format(settings.torrentShareRatioLimit))
            }
            Text(
                text = stringResource(R.string.settings_torrent_share_ratio, ratioLabel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val presets = remember { listOf(0.5f, 1.0f, 2.0f, 5.0f, 0f) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presets.forEach { preset ->
                    FilterChip(
                        selected = kotlin.math.abs(settings.torrentShareRatioLimit - preset) < 0.05f,
                        onClick = { viewModel.setTorrentShareRatioLimit(preset) },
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
                text = stringResource(R.string.settings_torrent_wifi_only),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            Switch(
                checked = settings.torrentWifiOnly,
                onCheckedChange = { viewModel.setTorrentWifiOnly(it) }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.settings_torrent_sequential_default),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            Switch(
                checked = settings.torrentSequentialDownloadDefault,
                onCheckedChange = { viewModel.setTorrentSequentialDownloadDefault(it) }
            )
        }

        Text(
            text = stringResource(R.string.settings_torrent_encryption_title),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val encModes = remember {
                listOf(
                    "PREFER" to R.string.settings_torrent_encryption_prefer,
                    "FORCE" to R.string.settings_torrent_encryption_force,
                    "DISABLED" to R.string.settings_torrent_encryption_disabled
                )
            }
            encModes.forEach { (modeKey, labelRes) ->
                FilterChip(
                    selected = settings.torrentEncryptionMode.equals(modeKey, ignoreCase = true),
                    onClick = { viewModel.setTorrentEncryptionMode(modeKey) },
                    label = { Text(stringResource(labelRes)) }
                )
            }
        }

        Text(
            text = stringResource(
                R.string.settings_torrent_max_connections,
                LocaleNumbers.integer(locale).format(settings.torrentMaxConnections.toLong())
            ),
            style = MaterialTheme.typography.bodySmall
        )
        Slider(
            value = settings.torrentMaxConnections.toFloat().coerceIn(20f, 250f),
            onValueChange = { viewModel.setTorrentMaxConnections(it.toInt()) },
            valueRange = 20f..250f
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        Text(
            text = stringResource(R.string.settings_torrent_speed_limits_title),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            CompactSettingsInput(
                value = dlLimitInput,
                onValueChange = { dlLimitInput = it.filter { c -> c.isDigit() } },
                label = stringResource(R.string.settings_torrent_dl_limit),
                placeholder = "0",
                ltr = true,
                keyboardType = KeyboardType.Number,
                modifier = Modifier.weight(1f)
            )
            CompactSettingsInput(
                value = ulLimitInput,
                onValueChange = { ulLimitInput = it.filter { c -> c.isDigit() } },
                label = stringResource(R.string.settings_torrent_ul_limit),
                placeholder = "0",
                ltr = true,
                keyboardType = KeyboardType.Number,
                modifier = Modifier.weight(1f)
            )
        }

        Button(
            onClick = {
                viewModel.setTorrentDownloadSpeedLimitKbps(dlLimitInput.toLongOrNull() ?: 0L)
                viewModel.setTorrentUploadSpeedLimitKbps(ulLimitInput.toLongOrNull() ?: 0L)
                viewModel.showBanner(savedMsg)
            },
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
        ) {
            Text(stringResource(R.string.settings_torrent_save_limits))
        }
    }
}
@Composable
private fun CompactSettingsInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String = "",
    supportingHint: String? = null,
    ltr: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    isPassword: Boolean = false,
    modifier: Modifier = Modifier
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
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        val boxContent: @Composable () -> Unit = {
            Surface(
                shape = RoundedCornerShape(10.dp),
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
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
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
            }
        }
        if (ltr) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                boxContent()
            }
        } else {
            boxContent()
        }
        if (!supportingHint.isNullOrBlank()) {
            Text(
                text = supportingHint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SiteProfilesCard(viewModel: TylosViewModel, settings: com.udm.data.AppSettings) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val profiles = remember(settings.siteProfilesJson) { SiteProfileCodec.decode(settings.siteProfilesJson) }
    var showEditorSheet by rememberSaveable { mutableStateOf(false) }
    var editingHostKey by rememberSaveable { mutableStateOf<String?>(null) }

    val editingProfile = remember(profiles, editingHostKey) {
        editingHostKey?.let { key -> profiles.firstOrNull { it.host == key } }
    }

    UdmCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.site_profiles_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.site_profiles_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            FilledTonalButton(
                onClick = {
                    editingHostKey = null
                    showEditorSheet = true
                },
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(34.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.action_add),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        if (profiles.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                profiles.forEach { profile ->
                    val summaryParts = buildList {
                        if (profile.maxConnections > 0) {
                            add(
                                stringResource(
                                    R.string.add_advanced_summary,
                                    LocaleNumbers.integer(locale).format(profile.maxConnections.toLong())
                                )
                            )
                        }
                        if (profile.speedLimitBytesPerSecond > 0L) {
                            add(SpeedFormat.format(profile.speedLimitBytesPerSecond, locale))
                        }
                        if (profile.wifiOnly) {
                            add(stringResource(R.string.network_type_wifi))
                        }
                        if (profile.bypassProxy) {
                            add(stringResource(R.string.add_proxy_direct))
                        }
                    }
                    Surface(
                        onClick = {
                            editingHostKey = profile.host
                            showEditorSheet = true
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = LatinText.host(profile.host),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (summaryParts.isNotEmpty()) {
                                    Text(
                                        text = summaryParts.joinToString(" • "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            IconButton(
                                onClick = { viewModel.deleteSiteProfile(profile.host) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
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

    if (showEditorSheet) {
        val sheetKey = editingProfile?.host ?: "__new__"
        var host by remember(sheetKey) { mutableStateOf(editingProfile?.host.orEmpty()) }
        var connections by remember(sheetKey) { mutableStateOf((editingProfile?.maxConnections ?: 0).toString()) }
        var speed by remember(sheetKey) {
            mutableStateOf(
                editingProfile?.speedLimitBytesPerSecond?.takeIf { it > 0L }?.let { (it / 1024L).toString() }.orEmpty()
            )
        }
        var wifiOnly by remember(sheetKey) { mutableStateOf(editingProfile?.wifiOnly == true) }
        var bypassProxy by remember(sheetKey) { mutableStateOf(editingProfile?.bypassProxy == true) }
        var userAgent by remember(sheetKey) { mutableStateOf(editingProfile?.userAgent.orEmpty()) }
        var referer by remember(sheetKey) { mutableStateOf(editingProfile?.referer.orEmpty()) }
        var authUsername by remember(sheetKey) { mutableStateOf(editingProfile?.authUsername.orEmpty()) }
        var authPassword by remember(sheetKey) { mutableStateOf("") }
        var showAdvancedFields by remember(sheetKey) {
            mutableStateOf(
                editingProfile != null && (
                        editingProfile.userAgent.isNotBlank() ||
                                editingProfile.referer.isNotBlank() ||
                                editingProfile.authUsername.isNotBlank()
                        )
            )
        }

        val normalizedHost = remember(host) { SiteProfileCodec.normalizeHost(host) }
        val editingHasSavedPassword = remember(profiles, normalizedHost) {
            normalizedHost.isNotBlank() && profiles.firstOrNull { it.host == normalizedHost }?.encryptedAuthPassword != null
        }
        val advRotation by animateFloatAsState(
            targetValue = if (showAdvancedFields) 180f else 0f,
            label = "siteProfileSheetAdvChevron"
        )

        ModalBottomSheet(
            onDismissRequest = { showEditorSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.site_profiles_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold
                    )
                    IconButton(
                        onClick = { showEditorSheet = false },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.common_close),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                CompactSettingsInput(
                    value = host,
                    onValueChange = { host = it.trim() },
                    label = stringResource(R.string.site_profile_host),
                    placeholder = "example.com",
                    ltr = true
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    CompactSettingsInput(
                        value = connections,
                        onValueChange = { connections = it.filter(Char::isDigit).take(2) },
                        label = stringResource(R.string.site_profile_connections),
                        placeholder = "0",
                        ltr = true,
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f)
                    )
                    CompactSettingsInput(
                        value = speed,
                        onValueChange = { speed = it.filter(Char::isDigit).take(10) },
                        label = stringResource(R.string.site_profile_speed_kbps),
                        placeholder = "0",
                        ltr = true,
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f)
                    )
                }

                SiteProfileSwitchRow(stringResource(R.string.site_profile_wifi_only), wifiOnly) { wifiOnly = it }
                SiteProfileSwitchRow(stringResource(R.string.site_profile_bypass_proxy), bypassProxy) { bypassProxy = it }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showAdvancedFields = !showAdvancedFields }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.site_profile_advanced_toggle),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .size(18.dp)
                            .rotate(advRotation)
                    )
                }

                AnimatedVisibility(
                    visible = showAdvancedFields,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompactSettingsInput(
                            value = userAgent,
                            onValueChange = { userAgent = it.take(1024) },
                            label = stringResource(R.string.site_profile_user_agent),
                            ltr = true
                        )
                        CompactSettingsInput(
                            value = referer,
                            onValueChange = { referer = it.take(2048) },
                            label = stringResource(R.string.site_profile_referer),
                            ltr = true
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CompactSettingsInput(
                                value = authUsername,
                                onValueChange = { authUsername = it.take(256) },
                                label = stringResource(R.string.site_profile_auth_username),
                                ltr = true,
                                modifier = Modifier.weight(1f)
                            )
                            CompactSettingsInput(
                                value = authPassword,
                                onValueChange = { authPassword = it },
                                label = stringResource(R.string.site_profile_auth_password),
                                supportingHint = if (editingHasSavedPassword && authPassword.isEmpty()) {
                                    stringResource(R.string.proxy_password_saved_hint)
                                } else null,
                                ltr = true,
                                isPassword = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { showEditorSheet = false },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(0.38f)
                            .height(42.dp)
                    ) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    Button(
                        enabled = normalizedHost.isNotBlank(),
                        onClick = {
                            viewModel.saveSiteProfile(
                                host,
                                connections.toIntOrNull() ?: 0,
                                speed.toLongOrNull() ?: 0L,
                                wifiOnly,
                                bypassProxy,
                                userAgent,
                                referer,
                                authUsername,
                                authPassword
                            )
                            showEditorSheet = false
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(0.62f)
                            .height(42.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.site_profile_save),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
@Composable
private fun SiteProfileSwitchRow(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        )
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}