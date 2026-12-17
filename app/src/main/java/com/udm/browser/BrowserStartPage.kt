package com.udm.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.ContextLocale
import com.udm.common.LocaleNumbers
import com.udm.common.SpeedFormat
import com.udm.data.AppSettings
import com.udm.data.DownloadEntity
import com.udm.designsystem.ThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private enum class SpeedDialTab {
    PINNED,
    MOST_VISITED
}

private enum class GradientColorSlot {
    TOP,
    BOTTOM
}

private sealed interface PinnedGridSlot {
    data class Site(val item: SpeedDialItem) : PinnedGridSlot
    data object AddTile : PinnedGridSlot
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BrowserStartPage(
    settings: AppSettings,
    liveColorPreview: StartColorPreview? = null,
    barPosition: BrowserBarPosition,
    adBlockLevel: AdBlockLevel,
    sessionBlockedCount: Int,
    selectedEngine: BrowserSearchEngine,
    speedDialItems: List<SpeedDialItem>,
    mostVisitedSites: List<MostVisitedSite>,
    favicons: Map<String, Bitmap>,
    hasActiveDownloads: Boolean,
    provideActiveDownloads: @Composable () -> List<DownloadEntity>,
    totalLiveSpeed: @Composable () -> Long,
    contentPadding: PaddingValues,
    onRequestFavicon: (String) -> Unit,
    onSelectEngine: (BrowserSearchEngine) -> Unit,
    onOpenFocusSearch: () -> Unit,
    onSearchOrNavigate: (String) -> Unit,
    onPasteFromClipboard: () -> String?,
    onEmptyClipboardNotice: () -> Unit,
    onAddSpeedDialClick: () -> Unit,
    onEditSpeedDialClick: (SpeedDialItem) -> Unit,
    onPinMostVisited: (MostVisitedSite) -> Unit,
    onOpenShield: () -> Unit,
    onOpenDownloads: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)

    val bgMode = remember(settings.browserStartBgMode, liveColorPreview) {
        liveColorPreview?.mode ?: StartBgMode.fromId(settings.browserStartBgMode)
    }
    val gradientPreset = remember(settings.browserStartGradientId, liveColorPreview) {
        if (liveColorPreview?.mode == StartBgMode.GRADIENT) {
            StartGradientPreset.CUSTOM
        } else {
            StartGradientPreset.fromId(settings.browserStartGradientId)
        }
    }
    val pinnedHosts = remember(speedDialItems) {
        speedDialItems.map { normalizeHost(it.url) }.toSet()
    }

    var selectedSpeedDialTab by remember { mutableStateOf(SpeedDialTab.PINNED) }
    var isSpeedDialEditMode by remember { mutableStateOf(false) }

    LaunchedEffect(speedDialItems, mostVisitedSites) {
        speedDialItems.forEach { onRequestFavicon(it.url) }
        mostVisitedSites.forEach { onRequestFavicon(it.url) }
    }

    LaunchedEffect(selectedSpeedDialTab) {
        if (selectedSpeedDialTab != SpeedDialTab.PINNED) {
            isSpeedDialEditMode = false
        }
    }

    // Load user wallpaper bitmap off the main thread with safe inSampleSize downsampling
    var rawWallpaper by remember(settings.browserStartWallpaperPath) {
        mutableStateOf<Bitmap?>(null)
    }
    LaunchedEffect(settings.browserStartWallpaperPath) {
        val path = settings.browserStartWallpaperPath
        val metrics = context.resources.displayMetrics
        rawWallpaper = if (!path.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                val f = File(path)
                if (f.exists()) {
                    runCatching {
                        decodeSampledWallpaper(f, metrics.widthPixels, metrics.heightPixels)
                    }.getOrNull()
                } else {
                    null
                }
            }
        } else {
            null
        }
    }

    // Software fallback blur for API 24..30 (API 31+ uses GPU Modifier.blur)
    val blurRadius = settings.browserStartWallpaperBlur.coerceIn(0f, 24f)
    var compatBlurredWallpaper by remember(rawWallpaper, blurRadius) {
        mutableStateOf<Bitmap?>(null)
    }
    LaunchedEffect(rawWallpaper, blurRadius) {
        val src = rawWallpaper
        compatBlurredWallpaper = if (
            src != null &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            blurRadius >= 1f
        ) {
            withContext(Dispatchers.Default) {
                createFastBlurredBitmap(src, (blurRadius / 2.2f).roundToInt().coerceIn(1, 10))
            }
        } else {
            null
        }
    }

    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val backgroundColor = MaterialTheme.colorScheme.background
    val surfaceColor = MaterialTheme.colorScheme.surface
    val hasPhotoBackdrop = bgMode == StartBgMode.WALLPAPER && rawWallpaper != null
    val hasRichBackdrop = hasPhotoBackdrop || bgMode == StartBgMode.GRADIENT

    val effectiveTopHex = liveColorPreview?.topHex ?: settings.browserStartCustomColorHex
    val effectiveBottomHex = liveColorPreview?.bottomHex ?: settings.browserStartCustomColorBottomHex

    val customTopColor = remember(effectiveTopHex, primaryColor) {
        effectiveTopHex
            .takeIf { it.startsWith("#") && it.length == 7 }
            ?.let { ThemeTokens.parseColor(it, primaryColor) }
    }
    val customBottomColor = remember(effectiveBottomHex, backgroundColor) {
        effectiveBottomHex
            .takeIf { it.startsWith("#") && it.length == 7 }
            ?.let { ThemeTokens.parseColor(it, backgroundColor) }
    }

    val effectiveSolidColor = if (bgMode == StartBgMode.SOLID && customTopColor != null) {
        customTopColor
    } else {
        backgroundColor
    }

    val gradientColors = remember(bgMode, gradientPreset, primaryColor, secondaryColor, backgroundColor, customTopColor, customBottomColor) {
        if (bgMode == StartBgMode.GRADIENT) {
            startPageGradientColors(
                preset = gradientPreset,
                primary = primaryColor,
                secondary = secondaryColor,
                background = backgroundColor,
                customTopColor = customTopColor,
                customBottomColor = customBottomColor
            )
        } else {
            emptyList()
        }
    }
    // Auto-Contrast luminance detection across solid, preset gradients & custom gradients
    val isLightBackdrop = remember(bgMode, hasPhotoBackdrop, effectiveSolidColor, backgroundColor, gradientColors) {
        when {
            hasPhotoBackdrop -> false
            bgMode == StartBgMode.SOLID -> effectiveSolidColor.luminance() > 0.45f
            bgMode == StartBgMode.GRADIENT && gradientColors.isNotEmpty() ->
                effectiveBackdropLuminance(gradientColors, backgroundColor) > 0.45f
            else -> backgroundColor.luminance() > 0.45f
        }
    }
    val onBackdropColor = if (hasPhotoBackdrop) {
        Color.White
    } else if (isLightBackdrop) {
        Color(0xFF111827)
    } else {
        Color(0xFFF3F4F6)
    }
    val onBackdropMutedColor = onBackdropColor.copy(alpha = 0.68f)
    val useLightBrandOnDarkBackdrop = hasPhotoBackdrop || (!isLightBackdrop && primaryColor.luminance() < 0.35f)
    val brandTintOnBackdrop = if (useLightBrandOnDarkBackdrop) Color.White else primaryColor

    val glassSurfaceColor = when {
        hasPhotoBackdrop -> surfaceColor.copy(alpha = 0.76f)
        bgMode == StartBgMode.GRADIENT && isLightBackdrop -> Color.White.copy(alpha = 0.78f)
        bgMode == StartBgMode.GRADIENT -> surfaceColor.copy(alpha = 0.80f)
        bgMode == StartBgMode.SOLID && customTopColor != null -> {
            if (isLightBackdrop) Color.Black.copy(alpha = 0.06f) else Color.White.copy(alpha = 0.07f)
        }
        else -> surfaceColor.copy(alpha = 0.92f)
    }
    val glassBorderColor = when {
        hasRichBackdrop && !isLightBackdrop -> Color.White.copy(alpha = 0.14f)
        hasRichBackdrop && isLightBackdrop -> Color.Black.copy(alpha = 0.10f)
        bgMode == StartBgMode.SOLID && customTopColor != null -> onBackdropColor.copy(alpha = 0.14f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    }

    val showCentralSearch = settings.browserStartShowSearch && barPosition == BrowserBarPosition.TOP

    Box(modifier = modifier.fillMaxSize()) {
        // 1. Dynamic Backdrop Layer
        when {
            hasPhotoBackdrop && rawWallpaper != null -> {
                val bmpToDraw = compatBlurredWallpaper ?: rawWallpaper!!
                val imageModifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurRadius > 0.5f) {
                    Modifier.fillMaxSize().blur(blurRadius.dp)
                } else {
                    Modifier.fillMaxSize()
                }
                Image(
                    bitmap = bmpToDraw.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = imageModifier
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = settings.browserStartWallpaperDim.coerceIn(0f, 0.85f)))
                )
            }
            bgMode == StartBgMode.GRADIENT -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(backgroundColor)
                        .background(Brush.verticalGradient(gradientColors))
                )
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(effectiveSolidColor)
                )
            }
        }

        // 2. Foreground Scrollable Modular Widgets
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
            contentPadding = contentPadding
        ) {
            // Widget 1: Tylos Brand Header + Compact Live Shield Badge
            if (settings.browserStartShowBrand) {
                item(key = "brand_header") {
                    val shieldEnabled = adBlockLevel != AdBlockLevel.OFF
                    val levelLabel = when (adBlockLevel) {
                        AdBlockLevel.OFF -> stringResource(R.string.browser_shield_level_off)
                        AdBlockLevel.STANDARD -> stringResource(R.string.browser_shield_level_standard)
                        AdBlockLevel.AGGRESSIVE -> stringResource(R.string.browser_shield_level_aggressive)
                    }
                    val liveBadgeText = when {
                        !shieldEnabled -> stringResource(R.string.browser_shield_live_off)
                        sessionBlockedCount > 0 -> stringResource(
                            R.string.browser_shield_live_active,
                            LocaleNumbers.integer(locale).format(sessionBlockedCount.toLong())
                        )
                        else -> stringResource(R.string.browser_shield_live_ready, levelLabel)
                    }

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(top = 14.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_tylos_mark),
                            contentDescription = null,
                            tint = brandTintOnBackdrop,
                            modifier = Modifier.size(64.dp)
                        )
                        Text(
                            text = "Tylos Browser",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = onBackdropColor
                        )

                        Surface(
                            onClick = onOpenShield,
                            shape = CircleShape,
                            color = if (shieldEnabled) {
                                if (useLightBrandOnDarkBackdrop) {
                                    Color.White.copy(alpha = if (hasPhotoBackdrop) 0.24f else 0.16f)
                                } else {
                                    primaryColor.copy(alpha = 0.14f)
                                }
                            } else {
                                glassSurfaceColor
                            },
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (shieldEnabled) brandTintOnBackdrop.copy(alpha = 0.42f) else glassBorderColor
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ShieldVectorIcon(
                                    active = shieldEnabled,
                                    tint = if (shieldEnabled) brandTintOnBackdrop else onBackdropMutedColor,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = liveBadgeText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (shieldEnabled) brandTintOnBackdrop else onBackdropMutedColor
                                )
                            }
                        }
                    }
                }
            }

            // Widget 2: Live Transfer Pill (shown automatically when downloads are active)
            if (settings.browserStartShowLiveTransfers && hasActiveDownloads) {
                item(key = "live_transfer_pill") {
                    LiveTransferPill(
                        provideActiveDownloads = provideActiveDownloads,
                        totalLiveSpeed = totalLiveSpeed,
                        glassColor = glassSurfaceColor,
                        borderColor = primaryColor.copy(alpha = 0.45f),
                        onClick = onOpenDownloads
                    )
                }
            }

            // Widget 3: Single Central Search Capsule (ONLY in TOP bar mode)
            if (showCentralSearch) {
                item(key = "glass_search") {
                    Surface(
                        onClick = onOpenFocusSearch,
                        shape = RoundedCornerShape(24.dp),
                        color = glassSurfaceColor,
                        border = BorderStroke(1.dp, glassBorderColor),
                        shadowElevation = 3.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CompactSearchEngineChip(
                                selectedEngine = selectedEngine,
                                onSelectEngine = onSelectEngine,
                                compact = false
                            )

                            Text(
                                text = stringResource(R.string.hint_search_or_url),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )

                            Surface(
                                onClick = {
                                    val clipUrl = onPasteFromClipboard()
                                    if (!clipUrl.isNullOrBlank()) {
                                        onSearchOrNavigate(clipUrl)
                                    } else {
                                        onEmptyClipboardNotice()
                                    }
                                },
                                shape = CircleShape,
                                color = primaryColor.copy(alpha = 0.14f),
                                modifier = Modifier.size(34.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    ClipboardVectorIcon(
                                        tint = primaryColor,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Widget 4: Calm, Open Speed Dial
            if (settings.browserStartShowSpeedDial) {
                item(key = "speed_dial_section") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(18.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                MinimalUnderlineTab(
                                    label = stringResource(R.string.browser_speed_dial_tab_pinned),
                                    selected = selectedSpeedDialTab == SpeedDialTab.PINNED,
                                    activeColor = onBackdropColor,
                                    inactiveColor = onBackdropMutedColor,
                                    indicatorColor = brandTintOnBackdrop,
                                    onClick = { selectedSpeedDialTab = SpeedDialTab.PINNED }
                                )
                                MinimalUnderlineTab(
                                    label = stringResource(R.string.browser_speed_dial_tab_frequent),
                                    selected = selectedSpeedDialTab == SpeedDialTab.MOST_VISITED,
                                    activeColor = onBackdropColor,
                                    inactiveColor = onBackdropMutedColor,
                                    indicatorColor = brandTintOnBackdrop,
                                    onClick = { selectedSpeedDialTab = SpeedDialTab.MOST_VISITED }
                                )
                            }

                            if (selectedSpeedDialTab == SpeedDialTab.PINNED && speedDialItems.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable { isSpeedDialEditMode = !isSpeedDialEditMode }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isSpeedDialEditMode) Icons.Default.Check else Icons.Default.Edit,
                                        contentDescription = null,
                                        tint = if (isSpeedDialEditMode) brandTintOnBackdrop else onBackdropMutedColor,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = stringResource(
                                            if (isSpeedDialEditMode) R.string.browser_speed_dial_done_mode
                                            else R.string.browser_speed_dial_edit_mode
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (isSpeedDialEditMode) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSpeedDialEditMode) brandTintOnBackdrop else onBackdropMutedColor
                                    )
                                }
                            }
                        }

                        AnimatedContent(
                            targetState = selectedSpeedDialTab,
                            label = "speed_dial_tab_switch"
                        ) { activeTab ->
                            when (activeTab) {
                                SpeedDialTab.PINNED -> {
                                    val slots = remember(speedDialItems) {
                                        speedDialItems.map { PinnedGridSlot.Site(it) } + PinnedGridSlot.AddTile
                                    }
                                    val rows = slots.chunked(4)
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(14.dp)
                                    ) {
                                        rows.forEach { rowSlots ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                rowSlots.forEach { slot ->
                                                    when (slot) {
                                                        is PinnedGridSlot.Site -> {
                                                            val host = normalizeHost(slot.item.url)
                                                            SpeedDialTile(
                                                                title = slot.item.title,
                                                                favicon = favicons[host],
                                                                tileBgColor = glassSurfaceColor,
                                                                tileBorderColor = glassBorderColor,
                                                                labelColor = onBackdropColor,
                                                                isEditMode = isSpeedDialEditMode,
                                                                showQuickPinBadge = false,
                                                                onQuickPinClick = null,
                                                                onClick = {
                                                                    if (isSpeedDialEditMode) {
                                                                        onEditSpeedDialClick(slot.item)
                                                                    } else {
                                                                        onSearchOrNavigate(slot.item.url)
                                                                    }
                                                                },
                                                                onLongClick = { onEditSpeedDialClick(slot.item) },
                                                                modifier = Modifier.weight(1f)
                                                            )
                                                        }
                                                        PinnedGridSlot.AddTile -> {
                                                            AddSpeedDialGridTile(
                                                                labelColor = onBackdropMutedColor,
                                                                onClick = {
                                                                    isSpeedDialEditMode = false
                                                                    onAddSpeedDialClick()
                                                                },
                                                                modifier = Modifier.weight(1f)
                                                            )
                                                        }
                                                    }
                                                }
                                                repeat(4 - rowSlots.size) {
                                                    Spacer(modifier = Modifier.weight(1f))
                                                }
                                            }
                                        }
                                    }
                                }

                                SpeedDialTab.MOST_VISITED -> {
                                    if (mostVisitedSites.isEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 22.dp, horizontal = 12.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = stringResource(R.string.browser_most_visited_empty),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = onBackdropMutedColor,
                                                textAlign = TextAlign.Center
                                            )
                                        }
                                    } else {
                                        val rows = mostVisitedSites.chunked(4)
                                        Column(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalArrangement = Arrangement.spacedBy(14.dp)
                                        ) {
                                            rows.forEach { rowSites ->
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    rowSites.forEach { site ->
                                                        val isAlreadyPinned = site.host in pinnedHosts
                                                        SpeedDialTile(
                                                            title = site.title,
                                                            favicon = favicons[site.host],
                                                            tileBgColor = glassSurfaceColor,
                                                            tileBorderColor = glassBorderColor,
                                                            labelColor = onBackdropColor,
                                                            isEditMode = false,
                                                            showQuickPinBadge = !isAlreadyPinned,
                                                            onQuickPinClick = { onPinMostVisited(site) },
                                                            onClick = { onSearchOrNavigate(site.url) },
                                                            onLongClick = { onPinMostVisited(site) },
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                    }
                                                    repeat(4 - rowSites.size) {
                                                        Spacer(modifier = Modifier.weight(1f))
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
internal fun CompactSearchEngineChip(
    selectedEngine: BrowserSearchEngine,
    onSelectEngine: (BrowserSearchEngine) -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val primaryColor = MaterialTheme.colorScheme.primary

    Box(modifier = modifier) {
        Surface(
            onClick = { expanded = true },
            shape = RoundedCornerShape(14.dp),
            color = primaryColor.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.28f))
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = if (compact) 7.dp else 9.dp,
                    vertical = if (compact) 4.dp else 6.dp
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (compact) selectedEngine.shortBadge else selectedEngine.label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = primaryColor,
                    maxLines = 1
                )
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.browser_search_engine_switch),
                    tint = primaryColor,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            BrowserSearchEngine.entries.forEach { engine ->
                val isSelected = engine == selectedEngine
                DropdownMenuItem(
                    text = {
                        Text(
                            text = engine.label,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) primaryColor else MaterialTheme.colorScheme.onSurface
                        )
                    },
                    trailingIcon = {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = primaryColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelectEngine(engine)
                    }
                )
            }
        }
    }
}

@Composable
internal fun ClipboardVectorIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.6.dp.toPx()
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.18f, h * 0.18f),
            size = Size(w * 0.64f, h * 0.72f),
            cornerRadius = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx()),
            style = Stroke(width = stroke)
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.34f, h * 0.08f),
            size = Size(w * 0.32f, h * 0.18f),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
            style = Stroke(width = stroke)
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.33f, h * 0.48f),
            end = Offset(w * 0.67f, h * 0.48f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.33f, h * 0.66f),
            end = Offset(w * 0.58f, h * 0.66f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun MinimalUnderlineTab(
    label: String,
    selected: Boolean,
    activeColor: Color,
    inactiveColor: Color,
    indicatorColor: Color,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 3.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) activeColor else inactiveColor
        )
        Box(
            modifier = Modifier
                .width(22.dp)
                .height(2.2.dp)
                .clip(CircleShape)
                .background(if (selected) indicatorColor else Color.Transparent)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SpeedDialTile(
    title: String,
    favicon: Bitmap?,
    tileBgColor: Color,
    tileBorderColor: Color,
    labelColor: Color,
    isEditMode: Boolean,
    showQuickPinBadge: Boolean,
    onQuickPinClick: (() -> Unit)?,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .then(clickModifier)
            .padding(vertical = 4.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Surface(
                shape = RoundedCornerShape(17.dp),
                color = tileBgColor,
                border = BorderStroke(
                    width = if (isEditMode) 1.5.dp else 1.dp,
                    color = if (isEditMode) primaryColor.copy(alpha = 0.72f) else tileBorderColor
                ),
                shadowElevation = 0.dp,
                modifier = Modifier.size(52.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (favicon != null) {
                        Image(
                            bitmap = favicon.asImageBitmap(),
                            contentDescription = title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .size(28.dp)
                                .clip(RoundedCornerShape(7.dp))
                        )
                    } else {
                        Text(
                            text = title.firstOrNull()?.uppercase() ?: "W",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = primaryColor
                        )
                    }
                }
            }

            if (isEditMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 4.dp, y = (-4).dp)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(primaryColor),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = stringResource(R.string.browser_speed_dial_edit),
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(11.dp)
                    )
                }
            } else if (showQuickPinBadge && onQuickPinClick != null) {
                Surface(
                    onClick = onQuickPinClick,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                    border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 4.dp, y = (-4).dp)
                        .size(20.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = stringResource(R.string.browser_speed_dial_pin_action),
                            tint = primaryColor,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
            }
        }

        Text(
            text = BidiText.auto(title),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = labelColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun AddSpeedDialGridTile(
    labelColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(17.dp),
            color = primaryColor.copy(alpha = 0.08f),
            border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.30f)),
            modifier = Modifier.size(52.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = stringResource(R.string.browser_speed_dial_add),
                    tint = primaryColor,
                    modifier = Modifier.size(21.dp)
                )
            }
        }
        Text(
            text = stringResource(R.string.browser_speed_dial_add_short),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = labelColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}
@Composable
private fun LiveTransferPill(
    provideActiveDownloads: @Composable () -> List<DownloadEntity>,
    totalLiveSpeed: @Composable () -> Long,
    glassColor: Color,
    borderColor: Color,
    onClick: () -> Unit
) {
    val activeDownloads = provideActiveDownloads()
    if (activeDownloads.isEmpty()) return
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val totalSpeed = totalLiveSpeed()
    val primaryColor = MaterialTheme.colorScheme.primary

    val totalKnown = activeDownloads.sumOf { it.totalBytes ?: 0L }
    val downloadedKnown = activeDownloads.sumOf {
        if ((it.totalBytes ?: 0L) > 0L) it.downloadedBytes.coerceAtMost(it.totalBytes!!) else 0L
    }
    val progress = if (totalKnown > 0L) {
        (downloadedKnown.toFloat() / totalKnown.toFloat()).coerceIn(0f, 1f)
    } else null

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = glassColor,
        border = BorderStroke(1.2.dp, borderColor),
        shadowElevation = 3.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(primaryColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = primaryColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(
                            R.string.browser_live_downloads_title,
                            LocaleNumbers.integer(locale).format(activeDownloads.size.toLong())
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${SpeedFormat.format(totalSpeed, locale)} • ${stringResource(R.string.browser_live_downloads_tap)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = primaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    tint = primaryColor,
                    modifier = Modifier.size(18.dp)
                )
            }
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    color = primaryColor,
                    trackColor = primaryColor.copy(alpha = 0.16f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape)
                )
            } else {
                LinearProgressIndicator(
                    color = primaryColor,
                    trackColor = primaryColor.copy(alpha = 0.16f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StartPageCustomizeSheet(
    settings: AppSettings,
    onDismiss: () -> Unit,
    onPreviewColorChange: (StartColorPreview?) -> Unit,
    onSelectBgMode: (StartBgMode) -> Unit,
    onSelectGradient: (StartGradientPreset) -> Unit,
    onSetCustomColorHex: (hex: String, mode: StartBgMode) -> Unit,
    onSetCustomGradientColors: (topHex: String, bottomHex: String) -> Unit,
    onPickWallpaperUri: (android.net.Uri) -> Unit,
    onRemoveWallpaper: () -> Unit,
    onDimChange: (Float) -> Unit,
    onBlurChange: (Float) -> Unit,
    onToggleBrand: (Boolean) -> Unit,
    onToggleSearch: (Boolean) -> Unit,
    onToggleSpeedDial: (Boolean) -> Unit,
    onToggleLiveTransfers: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val bgMode = StartBgMode.fromId(settings.browserStartBgMode)
    val gradientPreset = StartGradientPreset.fromId(settings.browserStartGradientId)
    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val backgroundColor = MaterialTheme.colorScheme.background

    val defaultTopHex = remember(primaryColor) { ThemeTokens.toHex(primaryColor) }
    val defaultBottomHex = remember(backgroundColor) { ThemeTokens.toHex(backgroundColor) }

    var showCustomColorPicker by remember { mutableStateOf(false) }
    var activeGradientSlot by remember { mutableStateOf(GradientColorSlot.TOP) }
    var draftTopHex by remember {
        mutableStateOf(
            settings.browserStartCustomColorHex.takeIf { it.startsWith("#") && it.length == 7 } ?: defaultTopHex
        )
    }
    var draftBottomHex by remember {
        mutableStateOf(
            settings.browserStartCustomColorBottomHex.takeIf { it.startsWith("#") && it.length == 7 } ?: defaultBottomHex
        )
    }

    LaunchedEffect(bgMode) {
        if (bgMode == StartBgMode.WALLPAPER) {
            showCustomColorPicker = false
            onPreviewColorChange(null)
        }
    }

    DisposableEffect(Unit) {
        onDispose { onPreviewColorChange(null) }
    }

    val galleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            onPickWallpaperUri(uri)
        }
    }

    val curatedGradients = remember {
        listOf(
            StartGradientPreset.OCEANIC to R.string.browser_gradient_oceanic,
            StartGradientPreset.INDIGO to R.string.browser_gradient_indigo,
            StartGradientPreset.EMERALD to R.string.browser_gradient_emerald,
            StartGradientPreset.AMETHYST to R.string.browser_gradient_amethyst,
            StartGradientPreset.AMBER to R.string.browser_gradient_amber,
            StartGradientPreset.TEAL to R.string.browser_gradient_teal,
            StartGradientPreset.CRIMSON to R.string.browser_gradient_crimson,
            StartGradientPreset.SUNSET to R.string.browser_gradient_sunset
        )
    }

    val curatedSolids = remember {
        listOf(
            "" to R.string.browser_solid_default,
            "#000000" to R.string.browser_solid_amoled,
            "#0F172A" to R.string.browser_solid_slate,
            "#090D1F" to R.string.browser_solid_navy,
            "#141210" to R.string.browser_solid_carbon
        )
    }

    ModalBottomSheet(
        onDismissRequest = {
            onPreviewColorChange(null)
            onDismiss()
        },
        scrimColor = Color.Black.copy(alpha = 0.22f),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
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
                    text = stringResource(R.string.browser_customize_start_page),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            // Background Mode
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.browser_bg_section),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StartBgMode.entries.forEach { mode ->
                            val labelRes = when (mode) {
                                StartBgMode.GRADIENT -> R.string.browser_bg_mode_gradient
                                StartBgMode.WALLPAPER -> R.string.browser_bg_mode_wallpaper
                                StartBgMode.SOLID -> R.string.browser_bg_mode_solid
                            }
                            FilterChip(
                                selected = bgMode == mode,
                                onClick = {
                                    onPreviewColorChange(null)
                                    if (mode == StartBgMode.WALLPAPER && settings.browserStartWallpaperPath.isNullOrBlank()) {
                                        galleryPicker.launch("image/*")
                                    } else {
                                        onSelectBgMode(mode)
                                    }
                                },
                                label = { Text(stringResource(labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            // Gradient Presets + Expandable 2-Color Custom Theme Builder (Top + Bottom + Swap)
            if (bgMode == StartBgMode.GRADIENT) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            curatedGradients.forEach { (preset, labelRes) ->
                                val selected = gradientPreset == preset && !showCustomColorPicker
                                val colors = startPageGradientColors(
                                    preset = preset,
                                    primary = primaryColor,
                                    secondary = secondaryColor,
                                    background = backgroundColor
                                )
                                SwatchPresetTile(
                                    label = stringResource(labelRes),
                                    selected = selected,
                                    brush = Brush.verticalGradient(colors),
                                    onClick = {
                                        showCustomColorPicker = false
                                        onPreviewColorChange(null)
                                        onSelectGradient(preset)
                                    }
                                )
                            }

                            CustomRainbowSwatchTile(
                                label = stringResource(R.string.browser_bg_custom_color),
                                selected = gradientPreset == StartGradientPreset.CUSTOM || showCustomColorPicker,
                                topColor = if (gradientPreset == StartGradientPreset.CUSTOM || showCustomColorPicker) {
                                    ThemeTokens.parseColor(draftTopHex, primaryColor)
                                } else null,
                                bottomColor = if (gradientPreset == StartGradientPreset.CUSTOM || showCustomColorPicker) {
                                    ThemeTokens.parseColor(draftBottomHex, backgroundColor)
                                } else null,
                                onClick = {
                                    showCustomColorPicker = !showCustomColorPicker
                                    if (showCustomColorPicker && gradientPreset != StartGradientPreset.CUSTOM) {
                                        onSetCustomGradientColors(draftTopHex, draftBottomHex)
                                    }
                                }
                            )
                        }

                        AnimatedVisibility(
                            visible = showCustomColorPicker,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                // Top Color / Bottom Color selector + Swap button
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    ColorSlotChip(
                                        label = stringResource(R.string.browser_bg_color_top),
                                        color = ThemeTokens.parseColor(draftTopHex, primaryColor),
                                        selected = activeGradientSlot == GradientColorSlot.TOP,
                                        onClick = { activeGradientSlot = GradientColorSlot.TOP },
                                        modifier = Modifier.weight(1f)
                                    )

                                    FilledTonalIconButton(
                                        onClick = {
                                            val oldTop = draftTopHex
                                            draftTopHex = draftBottomHex
                                            draftBottomHex = oldTop
                                            onSetCustomGradientColors(draftTopHex, draftBottomHex)
                                        },
                                        modifier = Modifier.size(38.dp)
                                    ) {
                                        SwapVerticalVectorIcon(
                                            tint = primaryColor,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }

                                    ColorSlotChip(
                                        label = stringResource(R.string.browser_bg_color_bottom),
                                        color = ThemeTokens.parseColor(draftBottomHex, backgroundColor),
                                        selected = activeGradientSlot == GradientColorSlot.BOTTOM,
                                        onClick = { activeGradientSlot = GradientColorSlot.BOTTOM },
                                        modifier = Modifier.weight(1f)
                                    )
                                }

                                val activeSlotHex = if (activeGradientSlot == GradientColorSlot.TOP) {
                                    draftTopHex
                                } else {
                                    draftBottomHex
                                }

                                StartPageHsvColorPicker(
                                    slotKey = activeGradientSlot.name,
                                    currentHex = activeSlotHex,
                                    onLivePreview = { liveHex ->
                                        if (activeGradientSlot == GradientColorSlot.TOP) {
                                            draftTopHex = liveHex
                                        } else {
                                            draftBottomHex = liveHex
                                        }
                                        onPreviewColorChange(
                                            StartColorPreview(
                                                mode = StartBgMode.GRADIENT,
                                                topHex = draftTopHex,
                                                bottomHex = draftBottomHex
                                            )
                                        )
                                    },
                                    onCommitColor = { finalHex ->
                                        if (activeGradientSlot == GradientColorSlot.TOP) {
                                            draftTopHex = finalHex
                                        } else {
                                            draftBottomHex = finalHex
                                        }
                                        onSetCustomGradientColors(draftTopHex, draftBottomHex)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Minimal / Solid Presets + Expandable Custom Color Picker
            if (bgMode == StartBgMode.SOLID) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val isCustomSolid = settings.browserStartCustomColorHex.isNotBlank() &&
                                curatedSolids.none { it.first.equals(settings.browserStartCustomColorHex, ignoreCase = true) }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            curatedSolids.forEach { (hex, labelRes) ->
                                val selected = settings.browserStartCustomColorHex.equals(hex, ignoreCase = true) && !showCustomColorPicker
                                val swatchColor = if (hex.isBlank()) backgroundColor else ThemeTokens.parseColor(hex, backgroundColor)
                                SwatchPresetTile(
                                    label = stringResource(labelRes),
                                    selected = selected,
                                    brush = Brush.verticalGradient(listOf(swatchColor, swatchColor)),
                                    onClick = {
                                        showCustomColorPicker = false
                                        onPreviewColorChange(null)
                                        onSetCustomColorHex(hex, StartBgMode.SOLID)
                                    }
                                )
                            }

                            CustomRainbowSwatchTile(
                                label = stringResource(R.string.browser_bg_custom_color),
                                selected = isCustomSolid || showCustomColorPicker,
                                topColor = if (isCustomSolid || showCustomColorPicker) {
                                    ThemeTokens.parseColor(draftTopHex, backgroundColor)
                                } else null,
                                bottomColor = if (isCustomSolid || showCustomColorPicker) {
                                    ThemeTokens.parseColor(draftTopHex, backgroundColor)
                                } else null,
                                onClick = { showCustomColorPicker = !showCustomColorPicker }
                            )
                        }

                        AnimatedVisibility(
                            visible = showCustomColorPicker,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            StartPageHsvColorPicker(
                                slotKey = "SOLID",
                                currentHex = draftTopHex,
                                onLivePreview = { liveHex ->
                                    draftTopHex = liveHex
                                    onPreviewColorChange(
                                        StartColorPreview(
                                            mode = StartBgMode.SOLID,
                                            topHex = liveHex
                                        )
                                    )
                                },
                                onCommitColor = { finalHex ->
                                    draftTopHex = finalHex
                                    onSetCustomColorHex(finalHex, StartBgMode.SOLID)
                                }
                            )
                        }
                    }
                }
            }

            // Wallpaper Gallery Picker + Dim & Blur Sliders
            if (bgMode == StartBgMode.WALLPAPER) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { galleryPicker.launch("image/*") },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.browser_wallpaper_choose))
                            }
                            if (!settings.browserStartWallpaperPath.isNullOrBlank()) {
                                OutlinedButton(onClick = onRemoveWallpaper) {
                                    Text(stringResource(R.string.browser_wallpaper_remove))
                                }
                            }
                        }

                        val dimPct = BidiText.ltr(
                            "${LocaleNumbers.integer(locale).format((settings.browserStartWallpaperDim * 100).roundToInt().toLong())}%"
                        )
                        Text(
                            text = stringResource(R.string.browser_wallpaper_dim, dimPct),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Slider(
                            value = settings.browserStartWallpaperDim,
                            onValueChange = onDimChange,
                            valueRange = 0f..0.85f
                        )

                        val blurStr = BidiText.ltr(
                            LocaleNumbers.integer(locale).format(settings.browserStartWallpaperBlur.roundToInt().toLong())
                        )
                        Text(
                            text = stringResource(R.string.browser_wallpaper_blur, blurStr),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Slider(
                            value = settings.browserStartWallpaperBlur,
                            onValueChange = onBlurChange,
                            valueRange = 0f..24f
                        )
                    }
                }
            }

            item { HorizontalDivider() }

            // Modular Widgets
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.browser_widgets_section),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    WidgetSwitchRow(
                        title = stringResource(R.string.browser_widget_brand),
                        checked = settings.browserStartShowBrand,
                        onCheckedChange = onToggleBrand
                    )
                    WidgetSwitchRow(
                        title = stringResource(R.string.browser_widget_search),
                        checked = settings.browserStartShowSearch,
                        onCheckedChange = onToggleSearch
                    )
                    WidgetSwitchRow(
                        title = stringResource(R.string.browser_widget_speed_dial),
                        checked = settings.browserStartShowSpeedDial,
                        onCheckedChange = onToggleSpeedDial
                    )
                    WidgetSwitchRow(
                        title = stringResource(R.string.browser_widget_live_downloads),
                        checked = settings.browserStartShowLiveTransfers,
                        onCheckedChange = onToggleLiveTransfers
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorSlotChip(
    label: String,
    color: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) primaryColor.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) primaryColor else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        ),
        modifier = modifier.height(40.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(color)
                    .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), CircleShape)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) primaryColor else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SwapVerticalVectorIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        // Left up arrow
        drawLine(tint, Offset(w * 0.32f, h * 0.80f), Offset(w * 0.32f, h * 0.22f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.18f, h * 0.36f), Offset(w * 0.32f, h * 0.20f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.46f, h * 0.36f), Offset(w * 0.32f, h * 0.20f), strokeWidth = sw, cap = StrokeCap.Round)
        // Right down arrow
        drawLine(tint, Offset(w * 0.68f, h * 0.20f), Offset(w * 0.68f, h * 0.78f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.54f, h * 0.64f), Offset(w * 0.68f, h * 0.80f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.82f, h * 0.64f), Offset(w * 0.68f, h * 0.80f), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
private fun SwatchPresetTile(
    label: String,
    selected: Boolean,
    brush: Brush,
    onClick: () -> Unit
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .width(68.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(3.dp)
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(brush)
                .border(
                    width = if (selected) 2.5.dp else 1.dp,
                    color = if (selected) primaryColor else MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(16.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CustomRainbowSwatchTile(
    label: String,
    selected: Boolean,
    topColor: Color?,
    bottomColor: Color?,
    onClick: () -> Unit
) {
    val rainbow = remember {
        listOf(
            Color(0xFFEF4444),
            Color(0xFFF59E0B),
            Color(0xFF10B981),
            Color(0xFF38BDF8),
            Color(0xFF6366F1),
            Color(0xFFEC4899),
            Color(0xFFEF4444)
        )
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .width(68.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(3.dp)
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(
                    if (topColor != null && bottomColor != null) {
                        Brush.verticalGradient(listOf(topColor, bottomColor))
                    } else if (topColor != null) {
                        Brush.verticalGradient(listOf(topColor, topColor.copy(alpha = 0.65f)))
                    } else {
                        Brush.sweepGradient(rainbow)
                    }
                )
                .border(
                    width = if (selected) 2.5.dp else 1.5.dp,
                    brush = Brush.sweepGradient(rainbow),
                    shape = RoundedCornerShape(16.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Edit,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Zero-jitter, 60fps HSV Color Picker:
 * - Captures drag immediately via awaitEachGesture so BottomSheet/LazyColumn never steals vertical drags.
 * - Updates pure RAM preview during drag; persists to DataStore ONLY when the finger lifts.
 */
@Composable
private fun StartPageHsvColorPicker(
    slotKey: String,
    currentHex: String,
    onLivePreview: (String) -> Unit,
    onCommitColor: (String) -> Unit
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

    val latestLivePreview by rememberUpdatedState(onLivePreview)
    val latestCommit by rememberUpdatedState(onCommitColor)

    var hue by remember(slotKey) { mutableFloatStateOf(hexToHsv(currentHex).first) }
    var saturation by remember(slotKey) { mutableFloatStateOf(hexToHsv(currentHex).second) }
    var value by remember(slotKey) { mutableFloatStateOf(hexToHsv(currentHex).third) }
    var hexInput by remember(slotKey) { mutableStateOf(currentHex) }
    var isDragging by remember { mutableStateOf(false) }

    LaunchedEffect(slotKey, currentHex) {
        if (!isDragging && !currentHex.equals(hexInput, ignoreCase = true)) {
            val (h, s, v) = hexToHsv(currentHex)
            hue = h
            saturation = s
            value = v
            hexInput = currentHex
        }
    }

    fun emitPreview(h: Float, s: Float, v: Float) {
        hue = h.coerceIn(0f, 360f)
        saturation = s.coerceIn(0f, 1f)
        value = v.coerceIn(0f, 1f)
        val newHex = ThemeTokens.toHex(Color.hsv(hue, saturation, value))
        hexInput = newHex
        latestLivePreview(newHex)
    }

    fun commitCurrent() {
        val finalHex = ThemeTokens.toHex(Color.hsv(hue, saturation, value))
        hexInput = finalHex
        latestCommit(finalHex)
    }

    fun applyImmediateHex(hex: String) {
        val (h, s, v) = hexToHsv(hex)
        hue = h
        saturation = s
        value = v
        hexInput = hex
        latestCommit(hex)
    }

    fun updateSv(pos: Offset, size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        val s = (pos.x / size.width.toFloat()).coerceIn(0f, 1f)
        val v = 1f - (pos.y / size.height.toFloat()).coerceIn(0f, 1f)
        emitPreview(hue, s, v)
    }

    fun updateHue(pos: Offset, size: IntSize) {
        if (size.width <= 0) return
        val h = ((pos.x / size.width.toFloat()) * 360f).coerceIn(0f, 360f)
        emitPreview(h, saturation, value)
    }

    val quickSwatches = remember {
        listOf(
            "#0EA5E9", "#2563EB", "#312E81", "#581C87",
            "#065F46", "#115E59", "#92400E", "#881337",
            "#1E293B", "#090D1F", "#000000"
        )
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 2D Saturation x Value Board (scroll-proof single gesture handler)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                    .pointerInput(slotKey) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            isDragging = true
                            updateSv(down.position, size)
                            drag(down.id) { change ->
                                change.consume()
                                updateSv(change.position, size)
                            }
                            isDragging = false
                            commitCurrent()
                        }
                    }
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(Brush.horizontalGradient(listOf(Color.White, Color.hsv(hue, 1f, 1f))))
                    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                    val cx = saturation * size.width
                    val cy = (1f - value) * size.height
                    drawCircle(
                        color = Color.White,
                        radius = 9.dp.toPx(),
                        center = Offset(cx, cy),
                        style = Stroke(width = 2.4.dp.toPx())
                    )
                    drawCircle(
                        color = Color.Black,
                        radius = 11.dp.toPx(),
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.dp.toPx())
                    )
                }
            }

            // Rainbow Hue Bar (scroll-proof single gesture handler)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(28.dp)
                    .clip(CircleShape)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .pointerInput(slotKey) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            isDragging = true
                            updateHue(down.position, size)
                            drag(down.id) { change ->
                                change.consume()
                                updateHue(change.position, size)
                            }
                            isDragging = false
                            commitCurrent()
                        }
                    }
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(
                        Brush.horizontalGradient(
                            listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)
                        )
                    )
                    val hx = (hue / 360f) * size.width
                    drawCircle(
                        color = Color.White,
                        radius = 10.dp.toPx(),
                        center = Offset(hx, size.height / 2f),
                        style = Stroke(width = 2.8.dp.toPx())
                    )
                }
            }

            // Quick Swatches
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                quickSwatches.forEach { swatchHex ->
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(ThemeTokens.parseColor(swatchHex))
                            .border(
                                width = if (hexInput.equals(swatchHex, true)) 2.dp else 1.dp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                shape = CircleShape
                            )
                            .clickable { applyImmediateHex(swatchHex) }
                    )
                }
            }

            // Preview + HEX Input
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.hsv(hue, saturation, value))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                )
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        value = hexInput,
                        onValueChange = { raw ->
                            hexInput = raw
                            val cleaned = raw.trim().removePrefix("#")
                            if (cleaned.length == 6 && cleaned.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                                applyImmediateHex("#${cleaned.uppercase(Locale.US)}")
                            }
                        },
                        label = { Text(stringResource(R.string.browser_bg_custom_color_hex)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun WidgetSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
fun SpeedDialEditDialog(
    editingItem: SpeedDialItem?,
    onDismiss: () -> Unit,
    onSave: (title: String, url: String) -> Unit,
    onDelete: (() -> Unit)? = null
) {
    var title by remember(editingItem) { mutableStateOf(editingItem?.title.orEmpty()) }
    var url by remember(editingItem) { mutableStateOf(editingItem?.url.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (editingItem == null) R.string.browser_speed_dial_add
                    else R.string.browser_speed_dial_edit
                )
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.browser_speed_dial_title_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text(stringResource(R.string.browser_speed_dial_url_label)) },
                        placeholder = { Text("https://example.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = url.trim().isNotBlank(),
                onClick = { onSave(title, url) }
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (editingItem != null && onDelete != null) {
                    TextButton(
                        onClick = onDelete,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text(stringResource(R.string.action_delete))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        }
    )
}

internal fun startPageGradientColors(
    preset: StartGradientPreset,
    primary: Color,
    secondary: Color,
    background: Color,
    customTopColor: Color? = null,
    customBottomColor: Color? = null
): List<Color> = when (preset) {
    StartGradientPreset.OCEANIC -> listOf(
        primary.copy(alpha = 0.28f),
        secondary.copy(alpha = 0.14f),
        background
    )
    StartGradientPreset.INDIGO -> listOf(
        Color(0xFF312E81).copy(alpha = 0.65f),
        Color(0xFF1E1B4B).copy(alpha = 0.42f),
        background
    )
    StartGradientPreset.EMERALD -> listOf(
        Color(0xFF065F46).copy(alpha = 0.52f),
        Color(0xFF064E3B).copy(alpha = 0.28f),
        background
    )
    StartGradientPreset.AMETHYST -> listOf(
        Color(0xFF581C87).copy(alpha = 0.52f),
        Color(0xFF3B0764).copy(alpha = 0.28f),
        background
    )
    StartGradientPreset.AMBER -> listOf(
        Color(0xFF92400E).copy(alpha = 0.42f),
        Color(0xFF451A03).copy(alpha = 0.22f),
        background
    )
    StartGradientPreset.TEAL -> listOf(
        Color(0xFF115E59).copy(alpha = 0.54f),
        Color(0xFF134E4A).copy(alpha = 0.26f),
        background
    )
    StartGradientPreset.CRIMSON -> listOf(
        Color(0xFF881337).copy(alpha = 0.50f),
        Color(0xFF4C0519).copy(alpha = 0.26f),
        background
    )
    StartGradientPreset.AURORA -> listOf(
        Color(0xFF0F766E).copy(alpha = 0.55f),
        primary.copy(alpha = 0.26f),
        Color(0xFF312E81).copy(alpha = 0.45f),
        background
    )
    StartGradientPreset.SUNSET -> listOf(
        Color(0xFFEA580C).copy(alpha = 0.40f),
        Color(0xFFBE185D).copy(alpha = 0.24f),
        background
    )
    StartGradientPreset.MIDNIGHT -> listOf(
        Color(0xFF1E1B4B).copy(alpha = 0.72f),
        Color(0xFF0F172A).copy(alpha = 0.88f),
        background
    )
    StartGradientPreset.CUSTOM -> {
        val top = customTopColor ?: primary
        if (customBottomColor != null) {
            listOf(top, lerp(top, customBottomColor, 0.5f), customBottomColor)
        } else {
            listOf(
                top.copy(alpha = 0.52f),
                top.copy(alpha = 0.22f),
                background
            )
        }
    }
}

private fun effectiveBackdropLuminance(
    gradientColors: List<Color>,
    baseBackground: Color
): Float {
    if (gradientColors.isEmpty()) return baseBackground.luminance()
    val composited = gradientColors.map { it.compositeOver(baseBackground) }
    return when (composited.size) {
        1 -> composited[0].luminance()
        2 -> composited[0].luminance() * 0.6f + composited[1].luminance() * 0.4f
        else -> {
            val midAvg = composited.subList(1, composited.lastIndex)
                .map { it.luminance() }
                .average()
                .toFloat()
            composited.first().luminance() * 0.55f +
                    midAvg * 0.30f +
                    composited.last().luminance() * 0.15f
        }
    }
}

private fun decodeSampledWallpaper(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val srcW = bounds.outWidth
    val srcH = bounds.outHeight
    if (srcW <= 0 || srcH <= 0) return null

    val maxEdge = maxOf(reqWidth, reqHeight).coerceIn(1280, 2560)
    val maxPixels = 4_500_000L
    var sample = 1
    while (
        (srcW / sample > maxEdge || srcH / sample > maxEdge) ||
        ((srcW.toLong() / sample) * (srcH.toLong() / sample) > maxPixels)
    ) {
        val next = sample * 2
        if (srcW / next < 320 && srcH / next < 320) break
        sample = next
    }

    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeFile(file.absolutePath, opts)
}

/**
 * Lightweight 2-pass separable box blur on a downscaled copy for Android 7–11 (API 24–30).
 */
private fun createFastBlurredBitmap(source: Bitmap, radius: Int): Bitmap {
    val maxDim = 220
    val scale = (maxDim.toFloat() / maxOf(source.width, source.height).coerceAtLeast(1)).coerceAtMost(1f)
    val w = (source.width * scale).roundToInt().coerceAtLeast(16)
    val h = (source.height * scale).roundToInt().coerceAtLeast(16)
    val small = Bitmap.createScaledBitmap(source, w, h, true)
    val pixels = IntArray(w * h)
    val temp = IntArray(w * h)
    small.getPixels(pixels, 0, w, 0, 0, w, h)

    val r = radius.coerceIn(1, 10)
    val window = r * 2 + 1

    repeat(2) {
        for (y in 0 until h) {
            val rowOffset = y * w
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -r..r) {
                val px = pixels[rowOffset + i.coerceIn(0, w - 1)]
                rSum += (px shr 16) and 0xFF
                gSum += (px shr 8) and 0xFF
                bSum += px and 0xFF
            }
            for (x in 0 until w) {
                temp[rowOffset + x] = (0xFF shl 24) or ((rSum / window) shl 16) or ((gSum / window) shl 8) or (bSum / window)
                val outPx = pixels[rowOffset + (x - r).coerceIn(0, w - 1)]
                val inPx = pixels[rowOffset + (x + r + 1).coerceIn(0, w - 1)]
                rSum += ((inPx shr 16) and 0xFF) - ((outPx shr 16) and 0xFF)
                gSum += ((inPx shr 8) and 0xFF) - ((outPx shr 8) and 0xFF)
                bSum += (inPx and 0xFF) - (outPx and 0xFF)
            }
        }
        for (x in 0 until w) {
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -r..r) {
                val px = temp[i.coerceIn(0, h - 1) * w + x]
                rSum += (px shr 16) and 0xFF
                gSum += (px shr 8) and 0xFF
                bSum += px and 0xFF
            }
            for (y in 0 until h) {
                pixels[y * w + x] = (0xFF shl 24) or ((rSum / window) shl 16) or ((gSum / window) shl 8) or (bSum / window)
                val outPx = temp[(y - r).coerceIn(0, h - 1) * w + x]
                val inPx = temp[(y + r + 1).coerceIn(0, h - 1) * w + x]
                rSum += ((inPx shr 16) and 0xFF) - ((outPx shr 16) and 0xFF)
                gSum += ((inPx shr 8) and 0xFF) - ((outPx shr 8) and 0xFF)
                bSum += (inPx and 0xFF) - (outPx and 0xFF)
            }
        }
    }

    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    out.setPixels(pixels, 0, w, 0, 0, w, h)
    if (small !== source) small.recycle()
    return out
}
