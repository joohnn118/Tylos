package com.udm.browser
import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.ContextLocale
import com.udm.common.LatinText
import com.udm.common.LocaleNumbers
import com.udm.data.AppSettings
import com.udm.designsystem.UdmSwitch
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
private enum class TabGridMode {
    NORMAL,
    PRIVATE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VisualTabGridSheet(
    tabs: List<BrowserTabUiState>,
    activeTabKey: String,
    thumbnailVersion: Int,
    getThumbnail: (String) -> Bitmap?,
    favicons: Map<String, Bitmap> = emptyMap(),
    currentPageUrl: String? = null,
    onRequestFavicon: (String) -> Unit = {},
    undoRecord: ClosedTabUndoRecord?,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onUndoCloseTab: () -> Unit,
    onDismissUndo: () -> Unit,
    onNewTab: () -> Unit,
    onOpenPrivateWindow: (String?) -> Unit,
    onCloseOtherTabs: () -> Unit,
    onCloseAllTabs: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current
    var gridMode by remember { mutableStateOf(TabGridMode.NORMAL) }

    val maxSheetHeight = remember(configuration.screenHeightDp) {
        (configuration.screenHeightDp * 0.84f).coerceAtLeast(300f).dp
    }
    val initialSlidePx = with(density) { 420.dp.toPx() }
    val minDismissDragPx = with(density) { 108.dp.toPx() }
    val dragTriggerPx = with(density) { 12.dp.toPx() }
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

    LaunchedEffect(tabs) {
        tabs.forEach { tab ->
            if (!tab.isStartPage && tab.url.isNotBlank()) {
                onRequestFavicon(tab.url)
            }
        }
    }

    fun requestDismiss() {
        if (isDismissing) return
        isDismissing = true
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
                (!fromHeader && dragOffsetPx > dragTriggerPx && velocityPx >= bodyFlingDismissVelocityPx)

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
                        onClick = {}
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                ) {
                    // Pinned Drag Handle + Top Segmented Switcher (Normal / Private)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .draggable(
                                state = headerDragState,
                                orientation = Orientation.Vertical,
                                onDragStopped = { velocity ->
                                    settleSheet(velocityPx = velocity, fromHeader = true)
                                }
                            )
                            .padding(horizontal = 16.dp)
                            .padding(top = 12.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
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
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TabModeSegmentChip(
                                        label = "${stringResource(R.string.browser_tabs_mode_normal)} (${LocaleNumbers.integer(locale).format(tabs.size.toLong())})",
                                        selected = gridMode == TabGridMode.NORMAL,
                                        isPrivateStyle = false,
                                        onClick = { gridMode = TabGridMode.NORMAL }
                                    )
                                    TabModeSegmentChip(
                                        label = stringResource(R.string.browser_tabs_mode_private),
                                        selected = gridMode == TabGridMode.PRIVATE,
                                        isPrivateStyle = true,
                                        onClick = { gridMode = TabGridMode.PRIVATE }
                                    )
                                }
                            }

                            if (gridMode == TabGridMode.NORMAL) {
                                FilledTonalIconButton(
                                    onClick = {
                                        onNewTab()
                                        onDismiss()
                                    },
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Add,
                                        contentDescription = stringResource(R.string.browser_new_tab),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .pointerInput(Unit) {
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
                            }
                            .nestedScroll(bodyNestedScroll)
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 18.dp)
                    ) {
                        AnimatedContent(
                            targetState = gridMode,
                            label = "tab_grid_mode_switch"
                        ) { mode ->
                            when (mode) {
                                TabGridMode.NORMAL -> {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.browser_tabs_swipe_hint),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 4.dp)
                                        )

                                        LazyVerticalGrid(
                                            columns = GridCells.Fixed(2),
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(12.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .weight(1f, fill = false)
                                                .heightIn(min = 190.dp, max = 450.dp)
                                        ) {
                                            items(tabs, key = { it.key }) { tab ->
                                                val thumb = remember(tab.key, thumbnailVersion) { getThumbnail(tab.key) }
                                                val host = normalizeHost(tab.url)
                                                VisualTabCard(
                                                    tab = tab,
                                                    isSelected = tab.key == activeTabKey,
                                                    thumbnail = thumb,
                                                    favicon = favicons[host],
                                                    onSelect = {
                                                        onSelectTab(tab.key)
                                                        onDismiss()
                                                    },
                                                    onClose = { onCloseTab(tab.key) }
                                                )
                                            }
                                        }

                                        AnimatedVisibility(
                                            visible = undoRecord != null,
                                            enter = slideInVertically { it } + fadeIn(),
                                            exit = slideOutVertically { it } + fadeOut()
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(14.dp),
                                                color = MaterialTheme.colorScheme.inverseSurface,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 14.dp, vertical = 6.dp),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.browser_tab_closed_undo),
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        color = MaterialTheme.colorScheme.inverseOnSurface,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                    TextButton(onClick = onUndoCloseTab) {
                                                        Text(
                                                            text = stringResource(R.string.browser_action_undo),
                                                            fontWeight = FontWeight.Bold,
                                                            color = MaterialTheme.colorScheme.inversePrimary
                                                        )
                                                    }
                                                    IconButton(
                                                        onClick = onDismissUndo,
                                                        modifier = Modifier.size(32.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Default.Close,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.inverseOnSurface,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            TextButton(
                                                onClick = onCloseOtherTabs,
                                                enabled = tabs.size > 1
                                            ) {
                                                Text(stringResource(R.string.browser_close_other_tabs))
                                            }
                                            TextButton(
                                                onClick = {
                                                    onCloseAllTabs()
                                                    onDismiss()
                                                },
                                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                            ) {
                                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(17.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(stringResource(R.string.browser_close_all_tabs))
                                            }
                                        }
                                    }
                                }

                                TabGridMode.PRIVATE -> {
                                    val privateAccent = Color(0xFFA78BFA)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState())
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(24.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
                                            border = BorderStroke(1.dp, privateAccent.copy(alpha = 0.45f)),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 8.dp)
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 20.dp, vertical = 24.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(12.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(56.dp)
                                                        .clip(RoundedCornerShape(18.dp))
                                                        .background(privateAccent.copy(alpha = 0.18f))
                                                        .border(1.dp, privateAccent.copy(alpha = 0.45f), RoundedCornerShape(18.dp)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.Lock,
                                                        contentDescription = null,
                                                        tint = privateAccent,
                                                        modifier = Modifier.size(28.dp)
                                                    )
                                                }

                                                Text(
                                                    text = stringResource(R.string.browser_private_panel_title),
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    textAlign = TextAlign.Center
                                                )

                                                Text(
                                                    text = stringResource(R.string.browser_private_panel_desc),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    textAlign = TextAlign.Center
                                                )

                                                Spacer(Modifier.height(4.dp))

                                                Button(
                                                    onClick = {
                                                        onDismiss()
                                                        onOpenPrivateWindow(null)
                                                    },
                                                    colors = ButtonDefaults.buttonColors(
                                                        containerColor = privateAccent,
                                                        contentColor = Color(0xFF140F2D)
                                                    ),
                                                    shape = RoundedCornerShape(16.dp),
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .heightIn(min = 46.dp)
                                                ) {
                                                    Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Spacer(Modifier.width(8.dp))
                                                    Text(
                                                        text = stringResource(R.string.browser_private_open_new),
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }

                                                if (!currentPageUrl.isNullOrBlank()) {
                                                    OutlinedButton(
                                                        onClick = {
                                                            onDismiss()
                                                            onOpenPrivateWindow(currentPageUrl)
                                                        },
                                                        shape = RoundedCornerShape(16.dp),
                                                        border = BorderStroke(1.dp, privateAccent.copy(alpha = 0.55f)),
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .heightIn(min = 44.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                                            contentDescription = null,
                                                            tint = privateAccent,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                        Spacer(Modifier.width(8.dp))
                                                        Text(
                                                            text = stringResource(R.string.browser_private_open_current),
                                                            color = privateAccent,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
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
                }
            }
        }
    }
}

@Composable
private fun TabModeSegmentChip(
    label: String,
    selected: Boolean,
    isPrivateStyle: Boolean,
    onClick: () -> Unit
) {
    val activeBg = if (isPrivateStyle) Color(0xFFA78BFA) else MaterialTheme.colorScheme.primary
    val activeFg = if (isPrivateStyle) Color(0xFF140F2D) else MaterialTheme.colorScheme.onPrimary

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (selected) activeBg else Color.Transparent
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (isPrivateStyle) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = if (selected) activeFg else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(13.dp)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) activeFg else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun VisualTabCard(
    tab: BrowserTabUiState,
    isSelected: Boolean,
    thumbnail: Bitmap?,
    favicon: Bitmap?,
    onSelect: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 96.dp.toPx() }
    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary

    var rawDragX by remember(tab.key) { mutableFloatStateOf(0f) }
    var isDragging by remember(tab.key) { mutableStateOf(false) }
    val animatedOffsetX by animateFloatAsState(
        targetValue = if (isDragging) rawDragX else 0f,
        label = "tab_card_swipe"
    )
    val offsetX = if (isDragging) rawDragX else animatedOffsetX
    val dismissFraction = (abs(offsetX) / (dismissThresholdPx * 1.6f)).coerceIn(0f, 0.7f)

    val cardTitle = when {
        tab.isStartPage -> stringResource(R.string.browser_start_page_title)
        tab.title.isNotBlank() -> tab.title
        tab.displayHost.isNotBlank() -> tab.displayHost
        else -> stringResource(R.string.browser_new_tab_title)
    }

    Surface(
        onClick = onSelect,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (isSelected) 2.2.dp else 1.dp,
            color = if (isSelected) primaryColor else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f)
        ),
        shadowElevation = if (isSelected) 5.dp else 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                translationX = offsetX
                rotationZ = (offsetX / 42f).coerceIn(-8f, 8f)
                alpha = 1f - dismissFraction
            }
            .pointerInput(tab.key) {
                detectHorizontalDragGestures(
                    onDragStart = { isDragging = true },
                    onHorizontalDrag = { _, dragAmount -> rawDragX += dragAmount },
                    onDragCancel = {
                        isDragging = false
                        rawDragX = 0f
                    },
                    onDragEnd = {
                        if (abs(rawDragX) >= dismissThresholdPx) {
                            onClose()
                        }
                        isDragging = false
                        rawDragX = 0f
                    }
                )
            }
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Card Header with real Favicon + Title + Close button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (isSelected) primaryColor.copy(alpha = 0.14f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                    )
                    .padding(start = 10.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (tab.isStartPage) {
                    Icon(
                        imageVector = Icons.Default.Home,
                        contentDescription = null,
                        tint = if (isSelected) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                } else if (favicon != null) {
                    Image(
                        bitmap = favicon.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(16.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(primaryColor.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = (tab.displayHost.firstOrNull() ?: 'W').uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = primaryColor
                        )
                    }
                }

                Text(
                    text = BidiText.auto(cardTitle),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.browser_close_tab),
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            // Visual Live Preview Area
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(152.dp)
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center
            ) {
                when {
                    tab.isStartPage -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.32f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(primaryColor.copy(alpha = 0.18f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Home,
                                        contentDescription = null,
                                        tint = primaryColor,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Text(
                                    text = "Tylos",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryColor
                                )
                            }
                        }
                    }
                    thumbnail != null -> {
                        Image(
                            bitmap = thumbnail.asImageBitmap(),
                            contentDescription = cardTitle,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    else -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(primaryColor.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (favicon != null) {
                                    Image(
                                        bitmap = favicon.asImageBitmap(),
                                        contentDescription = null,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                    )
                                } else {
                                    Text(
                                        text = (tab.displayHost.firstOrNull() ?: 'W').uppercase(),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = primaryColor
                                    )
                                }
                            }
                            Text(
                                text = LatinText.host(tab.displayHost.ifBlank { tab.url }),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // Bottom domain pill on thumbnail previews
                if (!tab.isStartPage && thumbnail != null && tab.displayHost.isNotBlank()) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(6.dp)
                    ) {
                        Text(
                            text = LatinText.host(tab.displayHost),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .widthIn(max = 104.dp)
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }

                // Live Shield badge overlay on card preview
                if (tab.blockedCount > 0) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                        border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.4f)),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            ShieldVectorIcon(
                                active = true,
                                tint = primaryColor,
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = LocaleNumbers.integer(locale).format(tab.blockedCount.toLong()),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = primaryColor
                            )
                        }
                    }
                }
            }
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SiteShieldSheet(
    host: String,
    blockedCount: Int,
    adBlockLevel: AdBlockLevel,
    isSiteAllowlisted: Boolean,
    blockPopups: Boolean,
    forceHttps: Boolean,
    onDismiss: () -> Unit,
    onToggleSiteAllowlist: () -> Unit,
    onSelectLevel: (AdBlockLevel) -> Unit,
    onTogglePopups: (Boolean) -> Unit,
    onToggleForceHttps: (Boolean) -> Unit,
    totalBlockedCount: Long = 0L
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val shieldActive = adBlockLevel != AdBlockLevel.OFF && !isSiteAllowlisted

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (shieldActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                            else MaterialTheme.colorScheme.surfaceVariant
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    ShieldVectorIcon(
                        active = shieldActive,
                        tint = if (shieldActive) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.browser_shield_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (host.isNotBlank()) LatinText.host(host)
                        else stringResource(R.string.browser_shield_global_scope),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = stringResource(
                            R.string.browser_shield_blocked_count,
                            LocaleNumbers.integer(locale).format(blockedCount.toLong())
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            if (totalBlockedCount > 0L && host.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ShieldVectorIcon(
                            active = shieldActive,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = stringResource(
                                R.string.browser_shield_total_blocked,
                                LocaleNumbers.integer(locale).format(totalBlockedCount)
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (host.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = stringResource(R.string.browser_shield_for_site),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(
                                    if (isSiteAllowlisted) R.string.browser_shield_site_paused
                                    else R.string.browser_shield_site_active
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        UdmSwitch(
                            checked = !isSiteAllowlisted,
                            onCheckedChange = { onToggleSiteAllowlist() }
                        )
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.browser_shield_level_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AdBlockLevel.entries.forEach { level ->
                        val labelRes = when (level) {
                            AdBlockLevel.OFF -> R.string.browser_shield_level_off
                            AdBlockLevel.STANDARD -> R.string.browser_shield_level_standard
                            AdBlockLevel.AGGRESSIVE -> R.string.browser_shield_level_aggressive
                        }
                        FilterChip(
                            selected = adBlockLevel == level,
                            onClick = { onSelectLevel(level) },
                            label = { Text(stringResource(labelRes)) },
                            modifier = Modifier.weight(1f)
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
                    text = stringResource(R.string.browser_setting_block_popups),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                UdmSwitch(checked = blockPopups, onCheckedChange = onTogglePopups)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.browser_setting_force_https),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                UdmSwitch(checked = forceHttps, onCheckedChange = onToggleForceHttps)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserSettingsSheet(
    settings: AppSettings,
    onDismiss: () -> Unit,
    onSetBarPosition: (BrowserBarPosition) -> Unit,
    onSetSearchEngine: (BrowserSearchEngine) -> Unit,
    onSetAdBlockLevel: (AdBlockLevel) -> Unit,
    onSetBlockPopups: (Boolean) -> Unit,
    onSetForceHttps: (Boolean) -> Unit,
    onSetForceDarkWeb: (Boolean) -> Unit,
    onSetJavaScriptEnabled: (Boolean) -> Unit,
    onSetDesktopDefault: (Boolean) -> Unit,
    onSetMediaNotificationEnabled: (Boolean) -> Unit = {},
    onRemoveAllowlistedHost: (String) -> Unit,
    onOpenCustomizeStartPage: () -> Unit,
    onClearBrowsingData: (clearCache: Boolean, clearCookies: Boolean, clearHistory: Boolean) -> Unit
) {
    val barPosition = BrowserBarPosition.fromId(settings.browserBarPosition)
    val searchEngine = BrowserSearchEngine.fromId(settings.defaultSearchEngine)
    val adBlockLevel = AdBlockLevel.fromId(settings.browserAdBlockLevel)

    var clearCache by remember { mutableStateOf(true) }
    var clearCookies by remember { mutableStateOf(false) }
    var clearHistory by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(bottom = 28.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.browser_settings),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            // 1. Appearance & Layout
            item {
                SettingsGroupCard(title = stringResource(R.string.browser_settings_section_appearance)) {
                    Text(
                        text = stringResource(R.string.browser_settings_bar_position),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = barPosition == BrowserBarPosition.BOTTOM,
                            onClick = { onSetBarPosition(BrowserBarPosition.BOTTOM) },
                            label = { Text(stringResource(R.string.browser_bar_bottom)) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = barPosition == BrowserBarPosition.TOP,
                            onClick = { onSetBarPosition(BrowserBarPosition.TOP) },
                            label = { Text(stringResource(R.string.browser_bar_top)) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    SettingsToggleRow(
                        label = stringResource(R.string.browser_force_dark_web),
                        checked = settings.browserForceDarkWeb,
                        onCheckedChange = onSetForceDarkWeb
                    )
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onOpenCustomizeStartPage()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.browser_customize_start_page))
                    }
                }
            }

            // 2. Search & Navigation
            item {
                SettingsGroupCard(title = stringResource(R.string.browser_settings_section_navigation)) {
                    Text(
                        text = stringResource(R.string.settings_default_search_engine),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BrowserSearchEngine.entries.forEach { engine ->
                            FilterChip(
                                selected = searchEngine == engine,
                                onClick = { onSetSearchEngine(engine) },
                                label = { Text(engine.label) }
                            )
                        }
                    }
                    SettingsToggleRow(
                        label = stringResource(R.string.browser_settings_js),
                        checked = settings.browserJavaScriptEnabled,
                        onCheckedChange = onSetJavaScriptEnabled
                    )
                    SettingsToggleRow(
                        label = stringResource(R.string.browser_settings_desktop_default),
                        checked = settings.browserDesktopDefault,
                        onCheckedChange = onSetDesktopDefault
                    )
                    SettingsToggleRow(
                        label = stringResource(R.string.browser_media_notif_setting),
                        checked = settings.browserMediaNotificationEnabled,
                        onCheckedChange = onSetMediaNotificationEnabled
                    )
                }
            }
            // 3. Privacy & Tylos Shield
            item {
                SettingsGroupCard(title = stringResource(R.string.browser_settings_section_privacy)) {
                    Text(
                        text = stringResource(R.string.browser_shield_level_title),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AdBlockLevel.entries.forEach { level ->
                            val labelRes = when (level) {
                                AdBlockLevel.OFF -> R.string.browser_shield_level_off
                                AdBlockLevel.STANDARD -> R.string.browser_shield_level_standard
                                AdBlockLevel.AGGRESSIVE -> R.string.browser_shield_level_aggressive
                            }
                            FilterChip(
                                selected = adBlockLevel == level,
                                onClick = { onSetAdBlockLevel(level) },
                                label = { Text(stringResource(labelRes)) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    SettingsToggleRow(
                        label = stringResource(R.string.browser_setting_block_popups),
                        checked = settings.browserBlockPopups,
                        onCheckedChange = onSetBlockPopups
                    )
                    SettingsToggleRow(
                        label = stringResource(R.string.browser_setting_force_https),
                        checked = settings.browserForceHttps,
                        onCheckedChange = onSetForceHttps
                    )

                    if (settings.browserShieldAllowlist.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            text = stringResource(R.string.browser_settings_allowlisted_sites),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        settings.browserShieldAllowlist.sorted().forEach { host ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = LatinText.host(host),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { onRemoveAllowlistedHost(host) },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.action_delete),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. Clear Browsing Data
            item {
                SettingsGroupCard(title = stringResource(R.string.browser_settings_section_clear_data)) {
                    ClearDataCheckRow(
                        label = stringResource(R.string.browser_clear_cache),
                        checked = clearCache,
                        onCheckedChange = { clearCache = it }
                    )
                    ClearDataCheckRow(
                        label = stringResource(R.string.browser_clear_cookies),
                        checked = clearCookies,
                        onCheckedChange = { clearCookies = it }
                    )
                    ClearDataCheckRow(
                        label = stringResource(R.string.browser_clear_history),
                        checked = clearHistory,
                        onCheckedChange = { clearHistory = it }
                    )
                    Button(
                        onClick = { onClearBrowsingData(clearCache, clearCookies, clearHistory) },
                        enabled = clearCache || clearCookies || clearHistory,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.browser_clear_selected_cta))
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}
@Composable
private fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        UdmSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
@Composable
private fun ClearDataCheckRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
    }
}
@Composable
internal fun ShieldVectorIcon(
    active: Boolean,
    tint: Color,
    modifier: Modifier = Modifier
) {
    val slashGapColor = MaterialTheme.colorScheme.surface
    Canvas(modifier = modifier) {
        val s = minOf(size.width, size.height) / 48f
        val ox = (size.width - 48f * s) / 2f
        val oy = (size.height - 48f * s) / 2f
        fun x(v: Float) = ox + v * s
        fun y(v: Float) = oy + v * s

        val fillAlpha = if (active) 0.17f else 0.06f
        val mainAlpha = if (active) 1.0f else 0.52f
        val secondaryAlpha = if (active) 0.72f else 0.36f

        val outerShield = Path().apply {
            moveTo(x(24.0f), y(5.0f))
            lineTo(x(30.2f), y(9.4f))
            lineTo(x(41.8f), y(11.2f))
            lineTo(x(39.0f), y(19.2f))
            cubicTo(x(38.1f), y(21.8f), x(37.4f), y(24.4f), x(36.2f), y(27.2f))
            cubicTo(x(33.6f), y(33.4f), x(29.5f), y(38.8f), x(24.0f), y(43.2f))
            cubicTo(x(18.5f), y(38.8f), x(14.4f), y(33.4f), x(11.8f), y(27.2f))
            cubicTo(x(10.6f), y(24.4f), x(9.9f), y(21.8f), x(9.0f), y(19.2f))
            lineTo(x(6.2f), y(11.2f))
            lineTo(x(17.8f), y(9.4f))
            close()
        }
        drawPath(outerShield, color = tint.copy(alpha = fillAlpha))
        drawPath(
            path = outerShield,
            color = tint.copy(alpha = mainAlpha),
            style = Stroke(width = 2.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        val leftWingTop = Path().apply {
            moveTo(x(10.4f), y(14.8f))
            lineTo(x(21.0f), y(21.2f))
            lineTo(x(19.8f), y(24.4f))
            lineTo(x(12.1f), y(19.8f))
            close()
        }
        val leftWingBottom = Path().apply {
            moveTo(x(13.2f), y(23.0f))
            lineTo(x(21.2f), y(27.6f))
            lineTo(x(20.4f), y(30.8f))
            lineTo(x(14.7f), y(27.4f))
            close()
        }
        val rightWingTop = Path().apply {
            moveTo(x(37.6f), y(14.8f))
            lineTo(x(27.0f), y(21.2f))
            lineTo(x(28.2f), y(24.4f))
            lineTo(x(35.9f), y(19.8f))
            close()
        }
        val rightWingBottom = Path().apply {
            moveTo(x(34.8f), y(23.0f))
            lineTo(x(26.8f), y(27.6f))
            lineTo(x(27.6f), y(30.8f))
            lineTo(x(33.3f), y(27.4f))
            close()
        }
        val crestHead = Path().apply {
            moveTo(x(24.0f), y(10.2f))
            lineTo(x(27.4f), y(15.2f))
            lineTo(x(24.0f), y(18.2f))
            lineTo(x(20.6f), y(15.2f))
            close()
        }
        val crestSpine = Path().apply {
            moveTo(x(24.0f), y(20.6f))
            lineTo(x(26.2f), y(24.5f))
            lineTo(x(24.0f), y(37.2f))
            lineTo(x(21.8f), y(24.5f))
            close()
        }

        val mainTint = tint.copy(alpha = mainAlpha)
        val secondaryTint = tint.copy(alpha = secondaryAlpha)
        drawPath(leftWingTop, color = mainTint)
        drawPath(leftWingBottom, color = secondaryTint)
        drawPath(rightWingTop, color = mainTint)
        drawPath(rightWingBottom, color = secondaryTint)
        drawPath(crestHead, color = mainTint)
        drawPath(crestSpine, color = mainTint)

        if (!active) {
            drawLine(
                color = slashGapColor,
                start = Offset(x(9.5f), y(9.5f)),
                end = Offset(x(38.5f), y(38.5f)),
                strokeWidth = 5.0f * s,
                cap = StrokeCap.Round
            )
            drawLine(
                color = tint,
                start = Offset(x(9.5f), y(9.5f)),
                end = Offset(x(38.5f), y(38.5f)),
                strokeWidth = 2.6f * s,
                cap = StrokeCap.Round
            )
        }
    }
}
@Composable
internal fun MoonVectorIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.62f, h * 0.14f)
            cubicTo(w * 0.30f, h * 0.16f, w * 0.12f, h * 0.48f, w * 0.26f, h * 0.74f)
            cubicTo(w * 0.40f, h * 0.94f, w * 0.72f, h * 0.92f, w * 0.86f, h * 0.70f)
            cubicTo(w * 0.58f, h * 0.72f, w * 0.46f, h * 0.40f, w * 0.62f, h * 0.14f)
            close()
        }
        drawPath(
            path = path,
            color = tint,
            style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}
