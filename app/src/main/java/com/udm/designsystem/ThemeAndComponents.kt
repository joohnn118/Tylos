package com.udm.designsystem

import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.udm.common.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class ThemeTokenSlot {
    PRIMARY,
    SECONDARY,
    BACKGROUND,
    SURFACE,
    NAVIGATION_BAR,
    TEXT_PRIMARY,
    TEXT_SECONDARY,
    ACTIVE,
    QUEUED,
    PAUSED,
    COMPLETED,
    FAILED,
    VERIFYING,
    PUBLISHING
}

data class WcagFinding(
    val slot: ThemeTokenSlot,
    val currentHex: String,
    val backgroundHex: String,
    val currentRatio: Float,
    val requiredRatio: Float,
    val suggestedHex: String
)

data class BuiltInThemePreset(
    val id: String,
    val nameEn: String,
    val nameFa: String,
    val mode: ThemeMode,
    val tokens: ThemeTokens
)

@Immutable
@Serializable
data class ThemeTokens(
    val primaryHex: String = "#38BDF8",
    val secondaryHex: String = "#7DD3FC",
    val backgroundHex: String = "#0B111A",
    val surfaceHex: String = "#131C28",
    val navigationBarHex: String = "#131C28",
    val textPrimaryHex: String = "#F1F5F9",
    val textSecondaryHex: String = "#94A3B8",
    val activeHex: String = "#34D399",
    val queuedHex: String = "#94A3B8",
    val pausedHex: String = "#FBBF24",
    val completedHex: String = "#34D399",
    val failedHex: String = "#F87171",
    val verifyingHex: String = "#60A5FA",
    val publishingHex: String = "#A78BFA",
    val density: LayoutDensity = LayoutDensity.STANDARD,
    val animationLevel: AnimationLevel = AnimationLevel.FULL,
    val cornerStyle: CornerStyle = CornerStyle.ROUND,
    val progressStyle: ProgressStyle = ProgressStyle.LIVING_STREAMS,
    val fontScale: Float = 1.0f,
    val usePersianFont: Boolean = true
) {
    val cardPadding: Dp
        get() = when (density) {
            LayoutDensity.COMPACT -> 10.dp
            LayoutDensity.STANDARD -> 14.dp
            LayoutDensity.COMFORTABLE -> 18.dp
        }

    val itemSpacing: Dp
        get() = when (density) {
            LayoutDensity.COMPACT -> 6.dp
            LayoutDensity.STANDARD -> 10.dp
            LayoutDensity.COMFORTABLE -> 14.dp
        }

    val cardCornerRadius: Dp
        get() = when (cornerStyle) {
            CornerStyle.SHARP -> 4.dp
            CornerStyle.SOFT -> 10.dp
            CornerStyle.ROUND -> 16.dp
            CornerStyle.PILL -> 24.dp
        }

    fun colorHexFor(slot: ThemeTokenSlot): String = when (slot) {
        ThemeTokenSlot.PRIMARY -> primaryHex
        ThemeTokenSlot.SECONDARY -> secondaryHex
        ThemeTokenSlot.BACKGROUND -> backgroundHex
        ThemeTokenSlot.SURFACE -> surfaceHex
        ThemeTokenSlot.NAVIGATION_BAR -> navigationBarHex
        ThemeTokenSlot.TEXT_PRIMARY -> textPrimaryHex
        ThemeTokenSlot.TEXT_SECONDARY -> textSecondaryHex
        ThemeTokenSlot.ACTIVE -> activeHex
        ThemeTokenSlot.QUEUED -> queuedHex
        ThemeTokenSlot.PAUSED -> pausedHex
        ThemeTokenSlot.COMPLETED -> completedHex
        ThemeTokenSlot.FAILED -> failedHex
        ThemeTokenSlot.VERIFYING -> verifyingHex
        ThemeTokenSlot.PUBLISHING -> publishingHex
    }

    fun withSlotColor(slot: ThemeTokenSlot, hex: String): ThemeTokens = when (slot) {
        ThemeTokenSlot.PRIMARY -> copy(primaryHex = hex)
        ThemeTokenSlot.SECONDARY -> copy(secondaryHex = hex)
        ThemeTokenSlot.BACKGROUND -> copy(backgroundHex = hex)
        ThemeTokenSlot.SURFACE -> copy(surfaceHex = hex)
        ThemeTokenSlot.NAVIGATION_BAR -> copy(navigationBarHex = hex)
        ThemeTokenSlot.TEXT_PRIMARY -> copy(textPrimaryHex = hex)
        ThemeTokenSlot.TEXT_SECONDARY -> copy(textSecondaryHex = hex)
        ThemeTokenSlot.ACTIVE -> copy(activeHex = hex)
        ThemeTokenSlot.QUEUED -> copy(queuedHex = hex)
        ThemeTokenSlot.PAUSED -> copy(pausedHex = hex)
        ThemeTokenSlot.COMPLETED -> copy(completedHex = hex)
        ThemeTokenSlot.FAILED -> copy(failedHex = hex)
        ThemeTokenSlot.VERIFYING -> copy(verifyingHex = hex)
        ThemeTokenSlot.PUBLISHING -> copy(publishingHex = hex)
    }

    fun statusColor(status: DownloadStatus): Color = when (status) {
        DownloadStatus.ACTIVE -> parseColor(activeHex, Color(0xFF34D399))
        DownloadStatus.QUEUED -> parseColor(queuedHex, Color(0xFF94A3B8))
        DownloadStatus.PAUSED -> parseColor(pausedHex, Color(0xFFFBBF24))
        DownloadStatus.COMPLETED -> parseColor(completedHex, Color(0xFF34D399))
        DownloadStatus.FAILED, DownloadStatus.CANCELLED -> parseColor(failedHex, Color(0xFFF87171))
        DownloadStatus.VERIFYING -> parseColor(verifyingHex, Color(0xFF60A5FA))
        DownloadStatus.PUBLISHING -> parseColor(publishingHex, Color(0xFFA78BFA))
    }

    fun hasSamePaletteAs(other: ThemeTokens): Boolean =
        primaryHex == other.primaryHex &&
                secondaryHex == other.secondaryHex &&
                backgroundHex == other.backgroundHex &&
                surfaceHex == other.surfaceHex &&
                navigationBarHex == other.navigationBarHex &&
                textPrimaryHex == other.textPrimaryHex &&
                textSecondaryHex == other.textSecondaryHex &&
                activeHex == other.activeHex &&
                queuedHex == other.queuedHex &&
                pausedHex == other.pausedHex &&
                completedHex == other.completedHex &&
                failedHex == other.failedHex &&
                verifyingHex == other.verifyingHex &&
                publishingHex == other.publishingHex

    companion object {
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

        val DefaultDark = ThemeTokens()

        val DefaultLight = ThemeTokens(
            primaryHex = "#1D4ED8",
            secondaryHex = "#0284C7",
            backgroundHex = "#F8FAFC",
            surfaceHex = "#FFFFFF",
            navigationBarHex = "#FFFFFF",
            textPrimaryHex = "#0F172A",
            textSecondaryHex = "#475569",
            activeHex = "#059669",
            queuedHex = "#64748B",
            pausedHex = "#B45309",
            completedHex = "#059669",
            failedHex = "#DC2626",
            verifyingHex = "#2563EB",
            publishingHex = "#7C3AED"
        )

        val AmoledBlack = ThemeTokens(
            primaryHex = "#38BDF8",
            secondaryHex = "#818CF8",
            backgroundHex = "#000000",
            surfaceHex = "#0A0E14",
            navigationBarHex = "#000000",
            textPrimaryHex = "#F8FAFC",
            textSecondaryHex = "#94A3B8",
            activeHex = "#22C55E",
            queuedHex = "#94A3B8",
            pausedHex = "#F59E0B",
            completedHex = "#22C55E",
            failedHex = "#EF4444",
            verifyingHex = "#38BDF8",
            publishingHex = "#A855F7"
        )

        val HighContrastDark = ThemeTokens(
            primaryHex = "#7DD3FC",
            secondaryHex = "#FDE047",
            backgroundHex = "#000000",
            surfaceHex = "#121212",
            navigationBarHex = "#000000",
            textPrimaryHex = "#FFFFFF",
            textSecondaryHex = "#E2E8F0",
            activeHex = "#4ADE80",
            queuedHex = "#CBD5E1",
            pausedHex = "#FACC15",
            completedHex = "#4ADE80",
            failedHex = "#FCA5A5",
            verifyingHex = "#7DD3FC",
            publishingHex = "#D8B4FE"
        )

        val WarmDusk = ThemeTokens(
            primaryHex = "#F59E0B",
            secondaryHex = "#FB923C",
            backgroundHex = "#14110F",
            surfaceHex = "#1E1916",
            navigationBarHex = "#1E1916",
            textPrimaryHex = "#FAF5F0",
            textSecondaryHex = "#B8AEA4",
            activeHex = "#34D399",
            queuedHex = "#A8A29E",
            pausedHex = "#FBBF24",
            completedHex = "#34D399",
            failedHex = "#F87171",
            verifyingHex = "#38BDF8",
            publishingHex = "#C084FC"
        )

        val EmeraldStream = ThemeTokens(
            primaryHex = "#10B981",
            secondaryHex = "#2DD4BF",
            backgroundHex = "#091512",
            surfaceHex = "#10221D",
            navigationBarHex = "#10221D",
            textPrimaryHex = "#ECFDF5",
            textSecondaryHex = "#99B8AE",
            activeHex = "#34D399",
            queuedHex = "#94A3B8",
            pausedHex = "#FBBF24",
            completedHex = "#34D399",
            failedHex = "#F87171",
            verifyingHex = "#38BDF8",
            publishingHex = "#A78BFA"
        )

        val builtInPresets: List<BuiltInThemePreset> = listOf(
            BuiltInThemePreset("default_dark", "Oceanic Dark", "تاریک اقیانوسی", ThemeMode.DARK, DefaultDark),
            BuiltInThemePreset("amoled_black", "AMOLED Black", "مشکی خالص (AMOLED)", ThemeMode.DARK, AmoledBlack),
            BuiltInThemePreset("emerald_stream", "Emerald Stream", "جریان زمردی", ThemeMode.DARK, EmeraldStream),
            BuiltInThemePreset("warm_dusk", "Warm Dusk", "غروب کهربایی", ThemeMode.DARK, WarmDusk),
            BuiltInThemePreset("high_contrast", "High Contrast", "کنتراست بالا", ThemeMode.DARK, HighContrastDark),
            BuiltInThemePreset("default_light", "Daylight Crisp", "روشن استاندارد", ThemeMode.LIGHT, DefaultLight)
        )

        fun findBuiltIn(id: String): ThemeTokens? =
            builtInPresets.firstOrNull { it.id == id }?.tokens

        fun parseColor(hex: String, fallback: Color = Color(0xFF38BDF8)): Color =
            runCatching {
                val cleaned = hex.trim().removePrefix("#")
                val value = cleaned.toLong(16)
                when (cleaned.length) {
                    6 -> Color((0xFF000000L or value).toInt())
                    8 -> Color(value.toInt())
                    else -> fallback
                }
            }.getOrDefault(fallback)

        fun toHex(color: Color): String {
            val r = (color.red * 255).toInt().coerceIn(0, 255)
            val g = (color.green * 255).toInt().coerceIn(0, 255)
            val b = (color.blue * 255).toInt().coerceIn(0, 255)
            return "#%02X%02X%02X".format(r, g, b)
        }

        fun autoOnColor(bg: Color): Color {
            val onWhite = contrastRatio(Color.White, bg)
            val onBlack = contrastRatio(Color(0xFF0B111A), bg)
            return if (onBlack >= onWhite) Color(0xFF0B111A) else Color.White
        }

        fun contrastRatio(fg: Color, bg: Color): Float {
            val l1 = fg.luminance()
            val l2 = bg.luminance()
            val lighter = max(l1, l2)
            val darker = min(l1, l2)
            return (lighter + 0.05f) / (darker + 0.05f)
        }

        fun auditContrast(tokens: ThemeTokens): List<WcagFinding> {
            val checks = listOf(
                Triple(ThemeTokenSlot.TEXT_PRIMARY, tokens.backgroundHex, 4.5f),
                Triple(ThemeTokenSlot.TEXT_PRIMARY, tokens.surfaceHex, 4.5f),
                Triple(ThemeTokenSlot.TEXT_SECONDARY, tokens.surfaceHex, 4.5f),
                Triple(ThemeTokenSlot.PRIMARY, tokens.surfaceHex, 3.0f),
                Triple(ThemeTokenSlot.ACTIVE, tokens.surfaceHex, 3.0f),
                Triple(ThemeTokenSlot.PAUSED, tokens.surfaceHex, 3.0f),
                Triple(ThemeTokenSlot.FAILED, tokens.surfaceHex, 3.0f),
                Triple(ThemeTokenSlot.VERIFYING, tokens.surfaceHex, 3.0f),
                Triple(ThemeTokenSlot.PUBLISHING, tokens.surfaceHex, 3.0f)
            )
            return checks.mapNotNull { (slot, bgHex, minRatio) ->
                val fgHex = tokens.colorHexFor(slot)
                val fg = parseColor(fgHex, Color.White)
                val bg = parseColor(bgHex, Color.Black)
                val ratio = contrastRatio(fg, bg)
                if (ratio < minRatio) {
                    WcagFinding(
                        slot = slot,
                        currentHex = fgHex,
                        backgroundHex = bgHex,
                        currentRatio = ratio,
                        requiredRatio = minRatio,
                        suggestedHex = autoFixContrast(fgHex, bgHex, minRatio)
                    )
                } else {
                    null
                }
            }
        }

        /**
         * Bidirectional HSL lightness bisection: preserves Hue & Saturation while finding
         * the nearest readable lightness that passes WCAG AA.
         */
        fun autoFixContrast(fgHex: String, bgHex: String, minRatio: Float = 4.5f): String {
            val fg = parseColor(fgHex, Color.White)
            val bg = parseColor(bgHex, Color.Black)
            if (contrastRatio(fg, bg) >= minRatio) return fgHex

            val (h, s, l) = rgbToHsl(fg.red, fg.green, fg.blue)
            val darker = bisectLightness(h, s, l, 0f, bg, minRatio)
            val lighter = bisectLightness(h, s, l, 1f, bg, minRatio)

            val darkerDelta = darker?.let { abs(rgbToHsl(it.red, it.green, it.blue).third - l) } ?: Float.MAX_VALUE
            val lighterDelta = lighter?.let { abs(rgbToHsl(it.red, it.green, it.blue).third - l) } ?: Float.MAX_VALUE

            val best = when {
                darker != null && darkerDelta <= lighterDelta -> darker
                lighter != null -> lighter
                else -> if (bg.luminance() > 0.5f) Color(0xFF0F172A) else Color(0xFFF8FAFC)
            }
            return toHex(best)
        }

        private fun bisectLightness(
            h: Float,
            s: Float,
            lStart: Float,
            lTarget: Float,
            bg: Color,
            minRatio: Float
        ): Color? {
            var lo = min(lStart, lTarget)
            var hi = max(lStart, lTarget)
            var best: Color? = null
            repeat(16) {
                val mid = (lo + hi) / 2f
                val candidate = hslToColor(h, s, mid)
                if (contrastRatio(candidate, bg) >= minRatio) {
                    best = candidate
                    if (lTarget < lStart) lo = mid else hi = mid
                } else {
                    if (lTarget < lStart) hi = mid else lo = mid
                }
            }
            return best
        }

        fun rgbToHsl(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val l = (maxC + minC) / 2f
            if (maxC == minC) return Triple(0f, 0f, l)
            val d = maxC - minC
            val s = if (l > 0.5f) d / (2f - maxC - minC) else d / (maxC + minC)
            val h = when (maxC) {
                r -> ((g - b) / d + (if (g < b) 6f else 0f))
                g -> ((b - r) / d + 2f)
                else -> ((r - g) / d + 4f)
            } / 6f
            return Triple(h.coerceIn(0f, 1f), s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
        }

        fun hslToColor(h: Float, s: Float, l: Float): Color {
            if (s == 0f) {
                val v = l.coerceIn(0f, 1f)
                return Color(v, v, v, 1f)
            }
            fun hue2rgb(p: Float, q: Float, tIn: Float): Float {
                var t = tIn
                if (t < 0f) t += 1f
                if (t > 1f) t -= 1f
                return when {
                    t < 1f / 6f -> p + (q - p) * 6f * t
                    t < 1f / 2f -> q
                    t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
                    else -> p
                }
            }
            val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
            val p = 2f * l - q
            val r = hue2rgb(p, q, h + 1f / 3f).coerceIn(0f, 1f)
            val g = hue2rgb(p, q, h).coerceIn(0f, 1f)
            val b = hue2rgb(p, q, h - 1f / 3f).coerceIn(0f, 1f)
            return Color(r, g, b, 1f)
        }

        fun toJson(tokens: ThemeTokens): String = json.encodeToString(tokens)

        fun fromJson(raw: String): ThemeTokens? =
            runCatching { json.decodeFromString<ThemeTokens>(raw) }.getOrNull()
    }
}
val LocalThemeTokens = staticCompositionLocalOf { ThemeTokens.DefaultLight }

object TylosTheme {
    val tokens: ThemeTokens
        @Composable get() = LocalThemeTokens.current
}

@Composable
fun TylosTheme(
    tokens: ThemeTokens = ThemeTokens.DefaultLight,
    themeMode: ThemeMode = ThemeMode.LIGHT,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val isPersianLocale = ContextLocale.isPersian(context)

    val useDark = when (themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }

    val effectiveTokens = when {
        !useDark && tokens.hasSamePaletteAs(ThemeTokens.DefaultDark) ->
            ThemeTokens.DefaultLight.copy(
                density = tokens.density,
                animationLevel = tokens.animationLevel,
                cornerStyle = tokens.cornerStyle,
                progressStyle = tokens.progressStyle,
                fontScale = tokens.fontScale,
                usePersianFont = tokens.usePersianFont
            )
        useDark && tokens.hasSamePaletteAs(ThemeTokens.DefaultLight) ->
            ThemeTokens.DefaultDark.copy(
                density = tokens.density,
                animationLevel = tokens.animationLevel,
                cornerStyle = tokens.cornerStyle,
                progressStyle = tokens.progressStyle,
                fontScale = tokens.fontScale,
                usePersianFont = tokens.usePersianFont
            )
        else -> tokens
    }

    val primary = ThemeTokens.parseColor(effectiveTokens.primaryHex, Color(0xFF38BDF8))
    val secondary = ThemeTokens.parseColor(effectiveTokens.secondaryHex, Color(0xFF7DD3FC))
    val bg = ThemeTokens.parseColor(effectiveTokens.backgroundHex, if (useDark) Color(0xFF0B111A) else Color(0xFFF8FAFC))
    val surface = ThemeTokens.parseColor(effectiveTokens.surfaceHex, if (useDark) Color(0xFF131C28) else Color.White)
    val navBar = ThemeTokens.parseColor(effectiveTokens.navigationBarHex, surface)
    val onBg = ThemeTokens.parseColor(effectiveTokens.textPrimaryHex, if (useDark) Color(0xFFF1F5F9) else Color(0xFF0F172A))
    val onSurfaceVar = ThemeTokens.parseColor(effectiveTokens.textSecondaryHex, if (useDark) Color(0xFF94A3B8) else Color(0xFF475569))

    val colorScheme = if (useDark) {
        darkColorScheme(
            primary = primary,
            onPrimary = ThemeTokens.autoOnColor(primary),
            secondary = secondary,
            onSecondary = ThemeTokens.autoOnColor(secondary),
            background = bg,
            surface = surface,
            surfaceContainer = navBar,
            surfaceContainerLow = surface,
            surfaceContainerHigh = surface,
            onBackground = onBg,
            onSurface = onBg,
            onSurfaceVariant = onSurfaceVar
        )
    } else {
        lightColorScheme(
            primary = primary,
            onPrimary = ThemeTokens.autoOnColor(primary),
            secondary = secondary,
            onSecondary = ThemeTokens.autoOnColor(secondary),
            background = bg,
            surface = surface,
            surfaceContainer = navBar,
            surfaceContainerLow = surface,
            surfaceContainerHigh = surface,
            onBackground = onBg,
            onSurface = onBg,
            onSurfaceVariant = onSurfaceVar
        )
    }

    val shapes = Shapes(
        small = RoundedCornerShape((effectiveTokens.cardCornerRadius.value * 0.6f).dp),
        medium = RoundedCornerShape(effectiveTokens.cardCornerRadius),
        large = RoundedCornerShape((effectiveTokens.cardCornerRadius.value * 1.25f).dp)
    )

    val scale = effectiveTokens.fontScale.coerceIn(0.85f, 1.35f)
    val applyPersianTypography = effectiveTokens.usePersianFont && isPersianLocale
    val activeFontFamily = if (applyPersianTypography) FontFamily.SansSerif else FontFamily.Default
    val lineHeightMultiplier = if (applyPersianTypography) 1.12f else 1.0f

    val baseType = Typography()
    val scaledTypography = remember(scale, activeFontFamily, lineHeightMultiplier) {
        fun scaleStyle(style: TextStyle): TextStyle {
            val scaledSize = if (style.fontSize.isSpecified) {
                (style.fontSize.value * scale).sp
            } else {
                style.fontSize
            }
            val scaledLineHeight = if (style.lineHeight.isSpecified) {
                (style.lineHeight.value * scale * lineHeightMultiplier).sp
            } else if (scaledSize.isSpecified) {
                (scaledSize.value * 1.35f * lineHeightMultiplier).sp
            } else {
                style.lineHeight
            }
            return style.copy(
                fontSize = scaledSize,
                lineHeight = scaledLineHeight,
                fontFamily = activeFontFamily
            )
        }
        baseType.copy(
            displayLarge = scaleStyle(baseType.displayLarge),
            displayMedium = scaleStyle(baseType.displayMedium),
            displaySmall = scaleStyle(baseType.displaySmall),
            headlineLarge = scaleStyle(baseType.headlineLarge),
            headlineMedium = scaleStyle(baseType.headlineMedium),
            headlineSmall = scaleStyle(baseType.headlineSmall),
            titleLarge = scaleStyle(baseType.titleLarge),
            titleMedium = scaleStyle(baseType.titleMedium),
            titleSmall = scaleStyle(baseType.titleSmall),
            bodyLarge = scaleStyle(baseType.bodyLarge),
            bodyMedium = scaleStyle(baseType.bodyMedium),
            bodySmall = scaleStyle(baseType.bodySmall),
            labelLarge = scaleStyle(baseType.labelLarge),
            labelMedium = scaleStyle(baseType.labelMedium),
            labelSmall = scaleStyle(baseType.labelSmall)
        )
    }

    CompositionLocalProvider(LocalThemeTokens provides effectiveTokens) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = shapes,
            typography = scaledTypography,
            content = content
        )
    }
}

@Composable
fun UdmCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val tokens = TylosTheme.tokens
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(tokens.cardCornerRadius),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(tokens.cardPadding),
            verticalArrangement = Arrangement.spacedBy(tokens.itemSpacing * 0.7f),
            content = content
        )
    }
}

/**
 * Living Streams progress visualizer: renders parallel segment lanes that merge cleanly
 * into a unified body upon completion, with reduced-motion and classic fallbacks.
 */
@Composable
fun LivingStreamsProgress(
    fraction: Float?,
    indicatorColor: Color,
    segmentCount: Int = 1,
    isActive: Boolean = fraction == null || fraction < 1f,
    modifier: Modifier = Modifier
) {
    val tokens = TylosTheme.tokens
    val safeFraction = fraction?.coerceIn(0f, 1f)
    val lanes = segmentCount.coerceIn(1, 8)
    val animate = isActive && tokens.animationLevel != AnimationLevel.OFF
    val pulseDuration = if (tokens.animationLevel == AnimationLevel.REDUCED) 2400 else 1200

    val infiniteTransition = rememberInfiniteTransition(label = "living_stream")
    val streamPhase by if (animate) {
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = pulseDuration, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "stream_phase"
        )
    } else {
        remember { mutableFloatStateOf(0f) }
    }

    when (tokens.progressStyle) {
        ProgressStyle.NUMERIC -> {
            val pct = safeFraction?.let { "${(it * 100).toInt()}%" } ?: "..."
            Text(
                text = pct,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = indicatorColor,
                modifier = modifier
            )
        }
        ProgressStyle.RING -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = modifier
            ) {
                if (safeFraction == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                        color = indicatorColor
                    )
                } else {
                    CircularProgressIndicator(
                        progress = { safeFraction },
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                        color = indicatorColor,
                        trackColor = indicatorColor.copy(alpha = 0.18f)
                    )
                    Text(
                        text = "${(safeFraction * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = indicatorColor
                    )
                }
            }
        }

        ProgressStyle.THIN_LINE, ProgressStyle.CLASSIC_BAR -> {
            val height = if (tokens.progressStyle == ProgressStyle.THIN_LINE) 3.dp else 7.dp
            if (safeFraction == null) {
                LinearProgressIndicator(
                    modifier = modifier
                        .fillMaxWidth()
                        .height(height)
                        .clip(CircleShape),
                    color = indicatorColor,
                    trackColor = indicatorColor.copy(alpha = 0.18f)
                )
            } else {
                LinearProgressIndicator(
                    progress = { safeFraction },
                    modifier = modifier
                        .fillMaxWidth()
                        .height(height)
                        .clip(CircleShape),
                    color = indicatorColor,
                    trackColor = indicatorColor.copy(alpha = 0.18f)
                )
            }
        }
        ProgressStyle.LIVING_STREAMS -> {
            val laneHeight = if (lanes > 1) 3.dp else 6.dp
            val gap = if (lanes > 1) 2.dp else 0.dp
            val totalHeight = (laneHeight * lanes) + (gap * (lanes - 1))

            Canvas(
                modifier = modifier
                    .fillMaxWidth()
                    .height(totalHeight)
            ) {
                val lanePx = laneHeight.toPx()
                val gapPx = gap.toPx()
                val radius = CornerRadius(lanePx / 2f, lanePx / 2f)

                for (i in 0 until lanes) {
                    val top = i * (lanePx + gapPx)
                    // Track
                    drawRoundRect(
                        color = indicatorColor.copy(alpha = 0.16f),
                        topLeft = Offset(0f, top),
                        size = Size(size.width, lanePx),
                        cornerRadius = radius
                    )

                    if (safeFraction == null) {
                        // Indeterminate flowing pulse per lane
                        val segWidth = size.width * 0.34f
                        val offsetPhase = (streamPhase + i * 0.17f) % 1f
                        val startX = (size.width + segWidth) * offsetPhase - segWidth
                        val clampedStart = startX.coerceIn(0f, size.width)
                        val clampedEnd = (startX + segWidth).coerceIn(0f, size.width)
                        if (clampedEnd > clampedStart) {
                            drawRoundRect(
                                color = indicatorColor,
                                topLeft = Offset(clampedStart, top),
                                size = Size(clampedEnd - clampedStart, lanePx),
                                cornerRadius = radius
                            )
                        }
                    } else {
                        // Subtle per-lane micro-variance that merges smoothly as fraction approaches 1.0
                        val mergeFactor = (1f - safeFraction).coerceIn(0f, 1f)
                        val laneSkew = if (lanes > 1) {
                            val variance = (((i % 3) - 1) * 0.035f) * mergeFactor
                            (safeFraction + variance).coerceIn(0f, 1f)
                        } else {
                            safeFraction
                        }
                        val fillWidth = size.width * laneSkew
                        if (fillWidth > 0f) {
                            drawRoundRect(
                                color = indicatorColor,
                                topLeft = Offset(0f, top),
                                size = Size(fillWidth, lanePx),
                                cornerRadius = radius
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun UdmProgressBar(
    fraction: Float?,
    indicatorColor: Color,
    segmentCount: Int = 1
) {
    LivingStreamsProgress(
        fraction = fraction,
        indicatorColor = indicatorColor,
        segmentCount = segmentCount
    )
}

@Composable
fun UdmFileNameText(name: String, modifier: Modifier = Modifier) {
    Text(
        text = BidiText.auto(name),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
    )
}

@Composable
fun StatusBadge(status: DownloadStatus, label: String) {
    val tokens = TylosTheme.tokens
    val color = tokens.statusColor(status)
    val icon: ImageVector = when (status) {
        DownloadStatus.ACTIVE -> Icons.Default.PlayArrow
        DownloadStatus.QUEUED -> Icons.Default.Info
        DownloadStatus.PAUSED -> Icons.Default.Warning
        DownloadStatus.COMPLETED -> Icons.Default.Check
        DownloadStatus.FAILED, DownloadStatus.CANCELLED -> Icons.Default.Close
        DownloadStatus.VERIFYING -> Icons.Default.Lock
        DownloadStatus.PUBLISHING -> Icons.Default.Refresh
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(13.dp)
        )
        Text(
            text = label,
            color = color,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun UdmEmptyState(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Default.Info
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp)
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}
