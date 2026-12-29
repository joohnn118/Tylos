package com.udm.browser

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.ByteFormat
import com.udm.common.ContextLocale
import com.udm.common.LatinText
import com.udm.common.LocaleNumbers
import com.udm.common.TechnicalClipboard

private enum class MediaFilterTab {
    ALL, VIDEO, AUDIO, HLS
}
@Composable
fun FloatingMediaGrabberPill(
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val primaryColor = MaterialTheme.colorScheme.primary

    val infiniteTransition = rememberInfiniteTransition(label = "media_grabber_pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.45f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "media_pulse_scale"
    )
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.55f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "media_pulse_alpha"
    )

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        border = BorderStroke(1.4.dp, primaryColor.copy(alpha = 0.75f)),
        shadowElevation = 6.dp,
        tonalElevation = 6.dp,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                modifier = Modifier.size(22.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .graphicsLayer {
                            scaleX = pulseScale
                            scaleY = pulseScale
                            alpha = pulseAlpha
                        }
                        .clip(CircleShape)
                        .background(primaryColor)
                )
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(primaryColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    DownloadArrowVectorIcon(
                        tint = primaryColor,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
            Text(
                text = stringResource(
                    R.string.media_grabber_pill_label,
                    LocaleNumbers.integer(locale).format(count.toLong())
                ),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaGrabberSheet(
    mediaItems: List<GrabbedMedia>,
    isProbing: Boolean,
    onRescan: () -> Unit,
    onDownloadMedia: (GrabbedMedia) -> Unit,
    onCopiedLink: () -> Unit,
    onDismiss: () -> Unit,
    onSelectVariant: (itemId: String, variantUrl: String) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)
    val clipboardUrlLabel = stringResource(R.string.clipboard_label_url)
    var selectedFilter by remember { mutableStateOf(MediaFilterTab.ALL) }

    val filtered = remember(mediaItems, selectedFilter) {
        when (selectedFilter) {
            MediaFilterTab.ALL -> mediaItems
            MediaFilterTab.VIDEO -> mediaItems.filter { it.kind == MediaKind.VIDEO }
            MediaFilterTab.AUDIO -> mediaItems.filter { it.kind == MediaKind.AUDIO }
            MediaFilterTab.HLS -> mediaItems.filter { it.kind == MediaKind.HLS_STREAM }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.media_grabber_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(
                            R.string.media_grabber_subtitle,
                            LocaleNumbers.integer(locale).format(mediaItems.size.toLong())
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FilledTonalButton(
                    onClick = onRescan,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier.heightIn(min = 40.dp)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.media_grabber_rescan))
                }
            }

            if (isProbing) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(CircleShape)
                )
            }

            // Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MediaFilterTab.entries.forEach { tab ->
                    val labelRes = when (tab) {
                        MediaFilterTab.ALL -> R.string.category_all
                        MediaFilterTab.VIDEO -> R.string.category_videos
                        MediaFilterTab.AUDIO -> R.string.category_audio
                        MediaFilterTab.HLS -> R.string.media_grabber_filter_hls
                    }
                    FilterChip(
                        selected = selectedFilter == tab,
                        onClick = { selectedFilter = tab },
                        label = { Text(stringResource(labelRes)) }
                    )
                }
            }

            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.media_grabber_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filtered, key = { it.id }) { item ->
                        MediaItemRow(
                            item = item,
                            locale = locale,
                            onSelectVariant = { variantUrl ->
                                onSelectVariant(item.id, variantUrl)
                            },
                            onCopyLink = { resolved ->
                                TechnicalClipboard.copyTechnical(
                                    context = context,
                                    label = clipboardUrlLabel,
                                    rawValue = resolved.url,
                                    kind = TechnicalClipboard.Kind.URL
                                )
                                onCopiedLink()
                            },
                            onDownload = { resolved ->
                                onDismiss()
                                onDownloadMedia(resolved)
                            }
                        )
                    }
                }
            }
        }
    }
}
@Composable
private fun MediaItemRow(
    item: GrabbedMedia,
    locale: java.util.Locale,
    onSelectVariant: (String) -> Unit,
    onCopyLink: (GrabbedMedia) -> Unit,
    onDownload: (GrabbedMedia) -> Unit
) {
    var localVariantUrl by remember(item.id, item.selectedVariantUrl, item.hlsVariants.size) {
        mutableStateOf(item.selectedVariantUrl ?: item.hlsVariants.firstOrNull()?.url)
    }
    val resolvedItem = remember(item, localVariantUrl) {
        item.resolvedForDownload(localVariantUrl)
    }
    val accent = when (resolvedItem.kind) {
        MediaKind.HLS_STREAM -> MaterialTheme.colorScheme.secondary
        MediaKind.AUDIO -> MaterialTheme.colorScheme.tertiary
        MediaKind.VIDEO -> MaterialTheme.colorScheme.primary
    }
    val badgeLabel = when (resolvedItem.kind) {
        MediaKind.HLS_STREAM -> if (resolvedItem.qualityLabel.isNullOrBlank() || resolvedItem.qualityLabel.equals("HLS", true)) "HLS" else "HLS • ${resolvedItem.qualityLabel}"
        MediaKind.AUDIO -> resolvedItem.extension.uppercase()
        MediaKind.VIDEO -> resolvedItem.qualityLabel?.let { "${resolvedItem.extension.uppercase()} • $it" }
            ?: resolvedItem.extension.uppercase()
    }
    val host = normalizeHost(resolvedItem.url)
    val metaLine = buildString {
        if (resolvedItem.contentLength != null && resolvedItem.contentLength > 0L) {
            if (resolvedItem.kind == MediaKind.HLS_STREAM) append("~")
            append(ByteFormat.format(resolvedItem.contentLength, locale))
        } else if (resolvedItem.kind == MediaKind.HLS_STREAM) {
            append(stringResource(R.string.media_grabber_hls_auto_merge))
        } else {
            append(stringResource(R.string.media_grabber_size_unknown))
        }
        if (resolvedItem.kind == MediaKind.HLS_STREAM && item.consolidatedTsCount > 0) {
            append(" • ")
            append(BidiText.ltr("${LocaleNumbers.integer(locale).format(item.consolidatedTsCount.toLong())} .ts"))
        }
        if (host.isNotBlank()) {
            append(" • ")
            append(LatinText.host(host))
        }
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (resolvedItem.kind == MediaKind.AUDIO) Icons.Default.Notifications else Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = BidiText.auto(resolvedItem.title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = accent.copy(alpha = 0.16f)
                ) {
                    Text(
                        text = BidiText.ltr(badgeLabel),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = accent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (item.kind == MediaKind.HLS_STREAM && item.hlsVariants.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item.hlsVariants.forEach { variant ->
                        val isSelected = variant.url == (localVariantUrl ?: item.hlsVariants.first().url)
                        val chipText = buildString {
                            append(variant.qualityLabel)
                            variant.estimatedBytes?.takeIf { it > 0L }?.let { bytes ->
                                append(" · ~")
                                append(ByteFormat.raw(bytes, locale))
                            }
                        }
                        Surface(
                            onClick = {
                                localVariantUrl = variant.url
                                onSelectVariant(variant.url)
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) accent.copy(alpha = 0.20f)
                            else MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                            border = BorderStroke(
                                width = if (isSelected) 1.2.dp else 1.dp,
                                color = if (isSelected) accent else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                            )
                        ) {
                            Text(
                                text = BidiText.ltr(chipText),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSelected) accent else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { onCopyLink(resolvedItem) }) {
                    Text(stringResource(R.string.action_copy_link))
                }
                Button(
                    onClick = { onDownload(resolvedItem) },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.heightIn(min = 38.dp)
                ) {
                    DownloadArrowVectorIcon(
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_download))
                }
            }
        }
    }
}

@Composable
internal fun DownloadArrowVectorIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 2.dp.toPx()
        // Vertical stem
        drawLine(
            color = tint,
            start = Offset(w * 0.50f, h * 0.14f),
            end = Offset(w * 0.50f, h * 0.68f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        // Arrow head
        val arrow = Path().apply {
            moveTo(w * 0.26f, h * 0.48f)
            lineTo(w * 0.50f, h * 0.72f)
            lineTo(w * 0.74f, h * 0.48f)
        }
        drawPath(
            path = arrow,
            color = tint,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        // Tray line
        drawLine(
            color = tint,
            start = Offset(w * 0.18f, h * 0.86f),
            end = Offset(w * 0.82f, h * 0.86f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}
