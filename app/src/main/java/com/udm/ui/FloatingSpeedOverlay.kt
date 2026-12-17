package com.udm.ui

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.udm.MainActivity
import com.udm.common.*
import com.udm.data.DownloadDao
import com.udm.data.SettingsDataStore
import com.udm.download.ProgressAggregator
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.hypot
import kotlin.math.roundToInt

@Singleton
class FloatingSpeedOverlayController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsDataStore: SettingsDataStore,
    private val aggregator: ProgressAggregator,
    private val downloadDao: DownloadDao,
    dispatchers: AppDispatchers
) {
    private data class OverlayRenderState(
        val enabled: Boolean,
        val onlyWhenActive: Boolean,
        val savedX: Int,
        val savedY: Int,
        val activeCount: Int,
        val isFinalizing: Boolean,
        val totalBytesPerSec: Long,
        val overallPercent: Int?
    )

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private val mainScope = CoroutineScope(SupervisorJob() + dispatchers.main)
    private val ioScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    private var observeJob: Job? = null
    private var overlayView: LinearLayout? = null
    private var dotView: View? = null
    private var speedTextView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var configCallbackRegistered = false

    private val configCallback = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            clampAndUpdatePosition(persist = true)
        }

        override fun onLowMemory() = Unit
    }

    fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }
    fun start() {
        mainScope.launch {
            if (observeJob?.isActive == true) return@launch
            if (!configCallbackRegistered) {
                runCatching {
                    context.registerComponentCallbacks(configCallback)
                    configCallbackRegistered = true
                }
            }

            observeJob = mainScope.launch {
                combine(
                    settingsDataStore.settings,
                    aggregator.liveSpeeds,
                    downloadDao.observeHostVisible()
                ) { appSettings, liveSpeeds, visibleRows ->
                    val activeCount = visibleRows.count {
                        it.status == DownloadStatus.ACTIVE ||
                                it.status == DownloadStatus.VERIFYING ||
                                it.status == DownloadStatus.PUBLISHING
                    }
                    val isFinalizing = visibleRows.any {
                        it.status == DownloadStatus.VERIFYING ||
                                it.status == DownloadStatus.PUBLISHING ||
                                it.finalizationState == FinalizationState.PUBLISHING
                    }
                    val knownSized = visibleRows.filter { (it.totalBytes ?: 0L) > 0L }
                    val totalAll = knownSized.sumOf { it.totalBytes ?: 0L }
                    val downloadedAll = knownSized.sumOf {
                        val t = it.totalBytes ?: 0L
                        it.downloadedBytes.coerceIn(0L, t)
                    }
                    val overallPercent = if (totalAll > 0L) {
                        ((downloadedAll * 100L) / totalAll).toInt().coerceIn(0, 100)
                    } else {
                        null
                    }

                    OverlayRenderState(
                        enabled = appSettings.floatingSpeedWindowEnabled,
                        onlyWhenActive = appSettings.floatingSpeedOnlyWhenActive,
                        savedX = appSettings.floatingSpeedX,
                        savedY = appSettings.floatingSpeedY,
                        activeCount = activeCount,
                        isFinalizing = isFinalizing,
                        totalBytesPerSec = liveSpeeds.values.sum(),
                        overallPercent = overallPercent
                    )
                }.collect { state ->
                    render(state)
                }
            }
        }
    }

    fun stopForCleanExit() {
        mainScope.launch {
            observeJob?.cancel()
            observeJob = null
            detachOverlay()
        }
    }
    fun resetPosition() {
        ioScope.launch {
            settingsDataStore.setFloatingSpeedPosition(-1, -1)
        }
        mainScope.launch {
            val view = overlayView ?: return@launch
            val lp = layoutParams ?: return@launch
            val (defaultX, defaultY) = defaultCoordinates()
            lp.x = defaultX
            lp.y = defaultY
            runCatching { windowManager?.updateViewLayout(view, lp) }
        }
    }

    private fun render(state: OverlayRenderState) {
        val shouldShow = state.enabled &&
                canDrawOverlays() &&
                (!state.onlyWhenActive || state.activeCount > 0)

        if (!shouldShow) {
            detachOverlay()
            return
        }

        val view = ensureOverlayAttached(state.savedX, state.savedY) ?: return
        val locale = ContextLocale.of(context)

        val dotBg = dotView?.background as? GradientDrawable
        dotBg?.setColor(
            when {
                state.isFinalizing -> Color.parseColor("#A78BFA")
                state.activeCount > 0 -> Color.parseColor("#34D399")
                else -> Color.parseColor("#64748B")
            }
        )

        val label = if (state.activeCount > 0) {
            val speedStr = SpeedFormat.raw(state.totalBytesPerSec, locale)
            val pctStr = state.overallPercent?.let {
                " • ${LocaleNumbers.integer(locale).format(it.toLong())}%"
            }.orEmpty()
            BidiText.ltr("↓ $speedStr$pctStr")
        } else {
            BidiText.ltr("Tylos • 0 B/s")
        }

        speedTextView?.text = label
        if (view.parent != null) {
            layoutParams?.let { lp ->
                runCatching { windowManager?.updateViewLayout(view, lp) }
                    .onFailure { detachOverlay() }
            }
        }
    }

    @SuppressLint("RtlHardcoded", "ClickableViewAccessibility")
    private fun ensureOverlayAttached(savedX: Int, savedY: Int): LinearLayout? {
        overlayView?.let { return it }
        val wm = windowManager ?: return null
        if (!canDrawOverlays()) return null

        val density = context.resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density).roundToInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(12f), dp(8f), dp(14f), dp(8f))
            elevation = dp(6f).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22f).toFloat()
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1f), Color.parseColor("#4D38BDF8"))
            }
        }

        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8f), dp(8f)).apply {
                marginEnd = dp(8f)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#34D399"))
            }
        }

        val textView = TextView(context).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_LTR
            text = BidiText.ltr("Tylos • 0 B/s")
        }

        container.addView(dot)
        container.addView(textView)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val (initX, initY) = if (savedX >= 0 && savedY >= 0) {
            clampCoordinates(savedX, savedY, dp(150f), dp(40f))
        } else {
            defaultCoordinates()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = initX
            y = initY
        }

        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false

        container.setOnTouchListener { v, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x
                    startY = lp.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val (clampedX, clampedY) = clampCoordinates(
                            rawX = startX + dx.roundToInt(),
                            rawY = startY + dy.roundToInt(),
                            viewWidth = v.width.coerceAtLeast(dp(120f)),
                            viewHeight = v.height.coerceAtLeast(dp(36f))
                        )
                        lp.x = clampedX
                        lp.y = clampedY
                        runCatching { wm.updateViewLayout(v, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        openMainApp()
                    } else {
                        val finalX = lp.x
                        val finalY = lp.y
                        ioScope.launch {
                            settingsDataStore.setFloatingSpeedPosition(finalX, finalY)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        val added = runCatching {
            wm.addView(container, params)
            true
        }.onFailure { err ->
            RedactingLogger.w(TAG, "Overlay addView failed: ${err.javaClass.simpleName}")
        }.getOrDefault(false)

        if (!added) return null

        overlayView = container
        dotView = dot
        speedTextView = textView
        layoutParams = params
        return container
    }

    private fun detachOverlay() {
        val view = overlayView ?: return
        overlayView = null
        dotView = null
        speedTextView = null
        layoutParams = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun clampAndUpdatePosition(persist: Boolean) {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val (clampedX, clampedY) = clampCoordinates(lp.x, lp.y, view.width, view.height)
        if (clampedX != lp.x || clampedY != lp.y) {
            lp.x = clampedX
            lp.y = clampedY
            runCatching { windowManager?.updateViewLayout(view, lp) }
            if (persist) {
                ioScope.launch {
                    settingsDataStore.setFloatingSpeedPosition(clampedX, clampedY)
                }
            }
        }
    }

    private fun clampCoordinates(
        rawX: Int,
        rawY: Int,
        viewWidth: Int,
        viewHeight: Int
    ): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val margin = (8f * dm.density).roundToInt()
        val maxX = (dm.widthPixels - viewWidth.coerceAtLeast(1) - margin).coerceAtLeast(margin)
        val maxY = (dm.heightPixels - viewHeight.coerceAtLeast(1) - margin).coerceAtLeast(margin)
        return rawX.coerceIn(margin, maxX) to rawY.coerceIn(margin, maxY)
    }

    private fun defaultCoordinates(): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val x = (16f * dm.density).roundToInt()
        val y = (96f * dm.density).roundToInt()
        return x to y
    }

    private fun openMainApp() {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { context.startActivity(intent) }
    }

    private companion object {
        const val TAG = "FloatingOverlay"
    }
}
