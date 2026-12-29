package com.udm.ui

import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.udm.R
import com.udm.common.*
import com.udm.data.AppSettings
import com.udm.data.DownloadEntity
import com.udm.data.DownloadSegmentEntity
import com.udm.designsystem.StatusBadge
import com.udm.designsystem.TylosTheme
import com.udm.network.NetworkModule
import com.udm.storage.CategoryFolderRouter
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@Immutable
internal class DownloadDetailsHostState(
    val itemState: State<DownloadEntity>,
    val settingsState: State<AppSettings>,
    val destinationLabelState: State<String?>,
    val speedFlow: Flow<Long>,
    val liveBytesFlow: Flow<Long?>,
    val segmentsFlow: Flow<List<DownloadSegmentEntity>>,
    val onRename: (String) -> Unit,
    val onChangeUrl: (String) -> Unit,
    val onRefreshUrl: () -> Unit,
    val onChangeConnections: (Int) -> Unit,
    val onChangeSpeedLimitKbps: (Long) -> Unit,
    val onVerify: () -> Unit,
    val onShare: (() -> Unit)?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadDetailsSheet(
    hostState: DownloadDetailsHostState,
    onDismiss: () -> Unit
) {
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current

    val maxSheetHeight = remember(configuration.screenHeightDp) {
        (configuration.screenHeightDp * 0.84f).coerceAtLeast(280f).dp
    }
    val initialSlidePx = with(density) { 420.dp.toPx() }
    val minDismissDragPx = with(density) { 108.dp.toPx() }
    val clearFocusThresholdPx = with(density) { 12.dp.toPx() }
    val bodyFlingDismissVelocityPx = with(density) { 680.dp.toPx() }
    val headerFlingDismissVelocityPx = with(density) { 520.dp.toPx() }

    var sheetHeightPx by remember { mutableFloatStateOf(0f) }
    var dragOffsetPx by remember { mutableFloatStateOf(initialSlidePx) }
    var isDismissing by remember { mutableStateOf(false) }
    var isUserTouchingBody by remember { mutableStateOf(false) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(Unit) {
        animate(
            initialValue = dragOffsetPx,
            targetValue = 0f,
            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
        ) { value, _ ->
            dragOffsetPx = value
        }
    }

    fun requestDismiss() {
        if (isDismissing) return
        isDismissing = true
        focusManager.clearFocus(force = true)
        settleJob?.cancel()
        settleJob = scope.launch {
            val target = maxOf(sheetHeightPx, initialSlidePx)
            animate(
                initialValue = dragOffsetPx,
                targetValue = target,
                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
            ) { value, _ ->
                dragOffsetPx = value
            }
            onDismiss()
        }
    }

    fun settleSheet(velocityPx: Float, fromHeader: Boolean) {
        if (isDismissing) return
        val dismissThreshold = if (sheetHeightPx > 0f) {
            minOf(minDismissDragPx, sheetHeightPx * 0.25f)
        } else {
            minDismissDragPx
        }
        val shouldDismiss = dragOffsetPx >= dismissThreshold ||
                (fromHeader && velocityPx >= headerFlingDismissVelocityPx) ||
                (!fromHeader && dragOffsetPx > clearFocusThresholdPx && velocityPx >= bodyFlingDismissVelocityPx)

        if (shouldDismiss) {
            requestDismiss()
        } else {
            settleJob?.cancel()
            settleJob = scope.launch {
                animate(
                    initialValue = dragOffsetPx,
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                ) { value, _ ->
                    dragOffsetPx = value
                }
            }
        }
    }

    fun applyDragDelta(delta: Float): Float {
        if (isDismissing) return 0f
        settleJob?.cancel()
        val next = (dragOffsetPx + delta).coerceAtLeast(0f)
        val consumed = next - dragOffsetPx
        dragOffsetPx = next
        if (next > clearFocusThresholdPx) {
            focusManager.clearFocus(force = true)
        }
        return consumed
    }

    val headerDragState = rememberDraggableState { delta ->
        applyDragDelta(delta)
    }

    val bodyNestedScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!isUserTouchingBody || isDismissing) return Offset.Zero
                if (dragOffsetPx > 0f && available.y != 0f) {
                    val consumedY = applyDragDelta(available.y)
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (!isUserTouchingBody || isDismissing) return Offset.Zero
                if (available.y > 0f) {
                    val consumedY = applyDragDelta(available.y)
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (dragOffsetPx > 0f) {
                    settleSheet(velocityPx = available.y, fromHeader = false)
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    Dialog(
        onDismissRequest = { requestDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.let { win ->
                win.setDimAmount(0f)
                win.setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
        }

        val containerColor = BottomSheetDefaults.ContainerColor
        val scrimColor = BottomSheetDefaults.ScrimColor
        val scrimBaseAlpha = if (scrimColor.alpha > 0f) scrimColor.alpha else 0.32f
        val referenceHeight = if (sheetHeightPx > 0f) sheetHeightPx else initialSlidePx
        val scrimFraction = (1f - (dragOffsetPx / referenceHeight)).coerceIn(0f, 1f)

        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(scrimColor.copy(alpha = scrimBaseAlpha * scrimFraction))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { requestDismiss() }
                    )
            )

            Surface(
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = containerColor,
                tonalElevation = 0.dp,
                shadowElevation = 12.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .imePadding()
                    .heightIn(max = maxSheetHeight)
                    .onSizeChanged { size ->
                        if (size.height > 0) {
                            sheetHeightPx = size.height.toFloat()
                        }
                    }
                    .offset { IntOffset(0, dragOffsetPx.roundToInt()) }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { focusManager.clearFocus() }
                    )
            ) {
                DownloadDetailsSheetContent(
                    item = hostState.itemState.value,
                    speedFlow = hostState.speedFlow,
                    liveBytesFlow = hostState.liveBytesFlow,
                    destinationLabel = hostState.destinationLabelState.value,
                    settings = hostState.settingsState.value,
                    segmentsFlow = hostState.segmentsFlow,
                    headerDragModifier = Modifier.draggable(
                        state = headerDragState,
                        orientation = Orientation.Vertical,
                        onDragStopped = { velocity ->
                            settleSheet(velocityPx = velocity, fromHeader = true)
                        }
                    ),
                    bodyNestedScroll = bodyNestedScroll,
                    bodyTouchTrackingModifier = Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val anyPressed = event.changes.any { it.pressed }
                                val wasTouching = isUserTouchingBody
                                isUserTouchingBody = anyPressed
                                if (wasTouching && !anyPressed && dragOffsetPx > 0f && !isDismissing && settleJob?.isActive != true) {
                                    settleSheet(velocityPx = 0f, fromHeader = false)
                                }
                            }
                        }
                    },
                    onRename = hostState.onRename,
                    onChangeUrl = hostState.onChangeUrl,
                    onRefreshUrl = hostState.onRefreshUrl,
                    onChangeConnections = hostState.onChangeConnections,
                    onChangeSpeedLimitKbps = hostState.onChangeSpeedLimitKbps,
                    onVerify = hostState.onVerify,
                    onShare = hostState.onShare
                )
            }
        }
    }
}

@Composable
private fun DownloadDetailsSheetContent(
    item: DownloadEntity,
    speedFlow: Flow<Long>,
    liveBytesFlow: Flow<Long?>,
    destinationLabel: String?,
    settings: AppSettings,
    segmentsFlow: Flow<List<DownloadSegmentEntity>>,
    headerDragModifier: Modifier,
    bodyNestedScroll: NestedScrollConnection,
    bodyTouchTrackingModifier: Modifier,
    onRename: (String) -> Unit,
    onChangeUrl: (String) -> Unit,
    onRefreshUrl: () -> Unit,
    onChangeConnections: (Int) -> Unit,
    onChangeSpeedLimitKbps: (Long) -> Unit,
    onVerify: () -> Unit,
    onShare: (() -> Unit)?
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val tokens = TylosTheme.tokens
    val sectionShape = RoundedCornerShape(tokens.cardCornerRadius)
    val scrollState = rememberScrollState()
    val editable = item.status == DownloadStatus.PAUSED ||
            item.status == DownloadStatus.QUEUED ||
            item.status == DownloadStatus.FAILED

    var name by rememberSaveable(item.id, item.fileName) { mutableStateOf(item.fileName) }
    var url by rememberSaveable(item.id, item.url) { mutableStateOf(item.url) }
    var speedLimit by rememberSaveable(item.id, item.speedLimitBytesPerSec) {
        mutableStateOf(if (item.speedLimitBytesPerSec > 0L) (item.speedLimitBytesPerSec / 1024L).toString() else "")
    }
    var sliderConnections by remember(item.id) {
        mutableFloatStateOf(
            item.connectionCount.toFloat().coerceIn(0f, NetworkModule.MAX_CONNECTIONS_PER_HOST.toFloat())
        )
    }
    LaunchedEffect(item.connectionCount) {
        sliderConnections = item.connectionCount.toFloat()
            .coerceIn(0f, NetworkModule.MAX_CONNECTIONS_PER_HOST.toFloat())
    }

    val effectiveTree = item.destinationTreeUri ?: settings.defaultDestinationTreeUri
    val privateStorageLabel = stringResource(R.string.archive_destination_private)
    val defaultPublicPath = remember(settings.folderRoutingEnabled, item.category) {
        if (settings.folderRoutingEnabled) {
            "Download/Tylos/${CategoryFolderRouter.folderNameFor(item.category)}"
        } else {
            "Download/Tylos"
        }
    }
    val readableDestination = remember(
        destinationLabel,
        item.publishTargetUri,
        effectiveTree,
        privateStorageLabel,
        defaultPublicPath
    ) {
        formatReadableDestination(
            destinationLabel = destinationLabel,
            publishTargetUri = item.publishTargetUri,
            treeUri = effectiveTree,
            privateFallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) defaultPublicPath else privateStorageLabel,
            mediaStoreFallback = defaultPublicPath
        )
    }
    val hasDistinctFinalUrl = !item.finalUrl.isNullOrBlank() && item.finalUrl != item.url
    val showHashSection = item.status == DownloadStatus.COMPLETED ||
            !item.expectedSha256.isNullOrBlank() ||
            !item.actualSha256.isNullOrBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
    ) {
        // Pinned Drag Handle + Header (always directly draggable to dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(headerDragModifier)
                .padding(horizontal = 18.dp)
                .padding(top = 12.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(2.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
                    modifier = Modifier.size(width = 36.dp, height = 4.dp)
                ) {}
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.download_details_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold
                )
                StatusBadge(status = item.status, label = detailsStatusLabel(item.status))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .then(bodyTouchTrackingModifier)
                .nestedScroll(bodyNestedScroll)
                .verticalScroll(scrollState)
                .padding(horizontal = 18.dp)
                .padding(top = 12.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Compact Quick Actions Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (item.status == DownloadStatus.COMPLETED && onShare != null) {
                    Button(
                        onClick = onShare,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Share,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.files_share),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                FilledTonalButton(
                    onClick = {
                        TechnicalClipboard.copyTechnical(context, "URL", item.url, TechnicalClipboard.Kind.URL)
                    },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                ) {
                    Text(
                        text = stringResource(R.string.download_details_copy_url),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = onRefreshUrl,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                ) {
                    Text(
                        text = stringResource(R.string.action_refresh_url),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Surface(
                shape = sectionShape,
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.34f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (editable) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text(stringResource(R.string.download_details_name)) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (name.trim() != item.fileName) {
                            Button(
                                onClick = { onRename(name) },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.download_details_save_name))
                            }
                        }

                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(
                                value = url,
                                onValueChange = { url = it },
                                label = { Text(stringResource(R.string.download_details_url)) },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (url.trim() != item.url) {
                            Button(
                                onClick = { onChangeUrl(url) },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.download_details_update_url))
                            }
                        }
                    } else {
                        DetailValue(stringResource(R.string.download_details_name), BidiText.auto(item.fileName), maxLines = 3)
                        DetailValue(stringResource(R.string.download_details_url), BidiText.ltr(item.url), maxLines = 3)
                    }

                    if (hasDistinctFinalUrl) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                DetailValue(
                                    stringResource(R.string.download_details_final_url),
                                    BidiText.ltr(item.finalUrl!!),
                                    maxLines = 2
                                )
                            }
                            TextButton(onClick = {
                                TechnicalClipboard.copyTechnical(context, "Final URL", item.finalUrl!!, TechnicalClipboard.Kind.URL)
                            }) {
                                Text(stringResource(R.string.download_details_copy_final_url))
                            }
                        }
                    }

                    if (!item.originPageUrl.isNullOrBlank()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                DetailValue(
                                    stringResource(R.string.nav_browser),
                                    LatinText.url(item.originPageUrl),
                                    maxLines = 2
                                )
                            }
                            TextButton(onClick = onRefreshUrl) {
                                Text(stringResource(R.string.action_refresh_url))
                            }
                        }
                    }
                }
            }
            Surface(
                shape = sectionShape,
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.40f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DetailValue(
                        label = stringResource(R.string.download_details_destination),
                        value = BidiText.ltr(readableDestination),
                        maxLines = 2
                    )
                    LiveTransferMetricsRow(
                        itemDownloadedBytes = item.downloadedBytes,
                        totalBytes = item.totalBytes,
                        speedFlow = speedFlow,
                        liveBytesFlow = liveBytesFlow,
                        locale = locale
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        DetailValue(
                            label = stringResource(R.string.download_details_range),
                            value = stringResource(
                                if (item.supportsRange) R.string.download_details_supported
                                else R.string.download_details_not_supported
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        DetailValue(
                            label = stringResource(R.string.download_details_created),
                            value = UdmDateFormatter.dateTime(context, item.createdAt, settings.calendarSystem),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (!item.mimeType.isNullOrBlank() || item.finishedAt != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (!item.mimeType.isNullOrBlank()) {
                                DetailValue(
                                    label = stringResource(R.string.download_details_mime),
                                    value = BidiText.ltr(item.mimeType),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            item.finishedAt?.let {
                                DetailValue(
                                    label = stringResource(R.string.download_details_completed),
                                    value = UdmDateFormatter.dateTime(context, it, settings.calendarSystem),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                    if (item.status == DownloadStatus.PAUSED) {
                        DetailValue(
                            label = stringResource(R.string.download_details_pause_reason),
                            value = stringResource(pauseReasonLabelRes(item.pauseReason))
                        )
                    }
                    item.errorCode?.let {
                        DetailValue(
                            label = stringResource(R.string.download_details_error),
                            value = "${BidiText.ltr(it)}${item.errorClass?.let { c -> " (${c.name})" }.orEmpty()}",
                            isError = true
                        )
                    }
                }
            }
            if (editable || item.speedLimitBytesPerSec > 0L) {
                Surface(
                    shape = sectionShape,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.40f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val displayConn = sliderConnections.toInt().coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.download_details_transfer_controls),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "${stringResource(R.string.download_details_connections)}: ${
                                    if (displayConn == 0) stringResource(R.string.connections_auto)
                                    else LocaleNumbers.integer(locale).format(displayConn.toLong())
                                }",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Slider(
                            value = sliderConnections,
                            onValueChange = { sliderConnections = it },
                            onValueChangeFinished = {
                                val target = sliderConnections.toInt().coerceIn(0, NetworkModule.MAX_CONNECTIONS_PER_HOST)
                                if (target != item.connectionCount) {
                                    onChangeConnections(target)
                                }
                            },
                            valueRange = 0f..NetworkModule.MAX_CONNECTIONS_PER_HOST.toFloat(),
                            steps = (NetworkModule.MAX_CONNECTIONS_PER_HOST - 1).coerceAtLeast(0),
                            enabled = editable
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.download_details_speed_limit),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.Medium
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(
                                            1.dp,
                                            if (speedLimit.isNotEmpty() && editable) {
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                            } else {
                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                                            }
                                        ),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(40.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .padding(horizontal = 11.dp),
                                            contentAlignment = Alignment.CenterStart
                                        ) {
                                            if (speedLimit.isEmpty()) {
                                                Text(
                                                    text = "0",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                                )
                                            }
                                            BasicTextField(
                                                value = speedLimit,
                                                onValueChange = { speedLimit = it.filter(Char::isDigit) },
                                                enabled = editable,
                                                singleLine = true,
                                                textStyle = MaterialTheme.typography.bodySmall.copy(
                                                    color = if (editable) MaterialTheme.colorScheme.onSurface
                                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                                ),
                                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    }
                                }
                                Button(
                                    onClick = { onChangeSpeedLimitKbps(speedLimit.toLongOrNull() ?: 0L) },
                                    enabled = editable,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                                    modifier = Modifier.height(40.dp)
                                ) {
                                    Text(stringResource(R.string.action_save))
                                }
                            }
                        }
                    }
                }
            }
            if (showHashSection) {
                Surface(
                    shape = sectionShape,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.40f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item.expectedSha256?.takeIf { it.isNotBlank() }?.let {
                            DetailValue(stringResource(R.string.download_details_expected_hash), BidiText.ltr(it), maxLines = 2)
                        }
                        item.actualSha256?.takeIf { it.isNotBlank() }?.let {
                            DetailValue(stringResource(R.string.download_details_actual_hash), BidiText.ltr(it), maxLines = 2)
                        }
                        if (item.status == DownloadStatus.COMPLETED) {
                            FilledTonalButton(
                                onClick = onVerify,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.action_verify_hash))
                            }
                        }
                    }
                }
            }
            LiveSegmentsSection(
                segmentsFlow = segmentsFlow,
                isActive = item.status == DownloadStatus.ACTIVE,
                sectionShape = sectionShape
            )
        }
    }
}

@Composable
private fun LiveTransferMetricsRow(
    itemDownloadedBytes: Long,
    totalBytes: Long?,
    speedFlow: Flow<Long>,
    liveBytesFlow: Flow<Long?>,
    locale: Locale
) {
    val speedBps by speedFlow.collectAsState(initial = 0L)
    val liveDownloadedBytes by liveBytesFlow.collectAsState(initial = null)
    val effectiveBytes = maxOf(itemDownloadedBytes, liveDownloadedBytes ?: 0L)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        DetailValue(
            label = stringResource(R.string.download_details_size),
            value = ByteFormat.formatProgress(effectiveBytes, totalBytes, locale),
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        DetailValue(
            label = stringResource(R.string.download_details_speed),
            value = SpeedFormat.format(speedBps, locale),
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun LiveSegmentsSection(
    segmentsFlow: Flow<List<DownloadSegmentEntity>>,
    isActive: Boolean,
    sectionShape: Shape
) {
    val segments by segmentsFlow.collectAsState(initial = emptyList())
    if (segments.isEmpty() && !isActive) return

    Surface(
        shape = sectionShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.40f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = stringResource(R.string.download_details_segments),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            SegmentVisualizer(segments)
        }
    }
}

private fun formatReadableDestination(
    destinationLabel: String?,
    publishTargetUri: String?,
    treeUri: String?,
    privateFallback: String,
    mediaStoreFallback: String
): String {
    val raw = treeUri ?: publishTargetUri
    if (!raw.isNullOrBlank()) {
        if (raw.startsWith("content://media/")) return mediaStoreFallback
        val decoded = runCatching { Uri.decode(raw) }.getOrDefault(raw)
        val treeMarker = "/tree/"
        val treeIdx = decoded.indexOf(treeMarker)
        if (treeIdx >= 0) {
            val afterTree = decoded.substring(treeIdx + treeMarker.length).substringBefore("/document/")
            val cleaned = afterTree.substringAfter(':', afterTree).trim('/')
            if (cleaned.isNotBlank()) return cleaned
        }
        if (decoded.startsWith("file://")) {
            val parent = decoded.removePrefix("file://").substringBeforeLast('/', "")
            if (parent.isNotBlank()) return parent.substringAfterLast('/')
        }
    }
    return destinationLabel?.takeIf { it.isNotBlank() } ?: privateFallback
}

@Composable
private fun detailsStatusLabel(status: DownloadStatus): String = when (status) {
    DownloadStatus.QUEUED -> stringResource(R.string.downloads_tab_queued)
    DownloadStatus.ACTIVE -> stringResource(R.string.downloads_tab_active)
    DownloadStatus.PAUSED -> stringResource(R.string.downloads_tab_paused)
    DownloadStatus.VERIFYING -> stringResource(R.string.status_verifying)
    DownloadStatus.PUBLISHING -> stringResource(R.string.status_publishing)
    DownloadStatus.COMPLETED -> stringResource(R.string.downloads_tab_completed)
    DownloadStatus.FAILED -> stringResource(R.string.downloads_tab_failed)
    DownloadStatus.CANCELLED -> stringResource(R.string.status_cancelled)
}

private fun pauseReasonLabelRes(reason: PauseReason): Int = when (reason) {
    PauseReason.USER -> R.string.pause_reason_user
    PauseReason.SYSTEM -> R.string.pause_reason_system
    PauseReason.PREEMPTED -> R.string.recovery_reason_preempted
    PauseReason.BATTERY -> R.string.pause_reason_battery
    PauseReason.NETWORK -> R.string.pause_reason_network
    PauseReason.QUOTA_EXCEEDED -> R.string.pause_reason_quota_exceeded
    PauseReason.SCHEDULE_WINDOW -> R.string.pause_reason_schedule_window
    PauseReason.NONE -> R.string.downloads_tab_paused
}

@Composable
private fun DetailValue(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 2,
    isError: Boolean = false
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SegmentVisualizer(segments: List<DownloadSegmentEntity>) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.surfaceVariant
    val done = MaterialTheme.colorScheme.tertiary
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(28.dp)
    ) {
        if (segments.isEmpty()) {
            drawLine(secondary, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 7.dp.toPx(), StrokeCap.Round)
        } else {
            val gap = 3.dp.toPx()
            val width = ((size.width - gap * (segments.size - 1)) / segments.size).coerceAtLeast(1f)
            segments.forEachIndexed { index, segment ->
                val left = index * (width + gap)
                val fraction = if (segment.endByte >= segment.startByte) {
                    ((segment.currentByte - segment.startByte).toFloat() / (segment.endByte - segment.startByte + 1).toFloat())
                        .coerceIn(0f, 1f)
                } else {
                    0f
                }
                drawLine(secondary, Offset(left, size.height / 2), Offset(left + width, size.height / 2), 7.dp.toPx(), StrokeCap.Round)
                val filled = if (segment.status == SegmentStatus.DONE) 1f else fraction
                if (filled > 0f) {
                    drawLine(
                        done.takeIf { segment.status == SegmentStatus.DONE } ?: primary,
                        Offset(left, size.height / 2),
                        Offset(left + width * filled, size.height / 2),
                        7.dp.toPx(),
                        StrokeCap.Round
                    )
                }
            }
        }
    }
}