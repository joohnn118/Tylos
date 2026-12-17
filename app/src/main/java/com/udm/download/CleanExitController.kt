package com.udm.download

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.udm.R
import com.udm.common.AppDispatchers
import com.udm.common.RedactingLogger
import com.udm.data.DownloadDao
import com.udm.data.SettingsDataStore
import com.udm.torrent.TorrentSessionManager
import com.udm.ui.FloatingSpeedOverlayController
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Zero-dependency activity tracker registered in Application.onCreate() so Cold Start stays fast
 * and Clean Exit knows whether the user is actively interacting with the app.
 */
object AppTaskRegistry : Application.ActivityLifecycleCallbacks {
    private val startedCount = AtomicInteger(0)
    private val activities = CopyOnWriteArrayList<WeakReference<Activity>>()
    private val needsOverlayRestart = AtomicBoolean(false)

    @Volatile
    var onForegroundStarted: (() -> Unit)? = null

    fun isAppInForeground(): Boolean = startedCount.get() > 0

    fun markNeedsOverlayRestart() {
        needsOverlayRestart.set(true)
    }

    fun consumeNeedsOverlayRestart(): Boolean = needsOverlayRestart.getAndSet(false)

    fun finishAllActivities() {
        val snapshot = activities.toList()
        activities.clear()
        for (ref in snapshot) {
            val activity = ref.get() ?: continue
            if (!activity.isFinishing && !activity.isDestroyed) {
                runCatching { activity.finishAndRemoveTask() }
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        pruneDeadRefs()
        activities.add(WeakReference(activity))
    }

    override fun onActivityStarted(activity: Activity) {
        val nowStarted = startedCount.incrementAndGet()
        if (nowStarted == 1) {
            onForegroundStarted?.invoke()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        val remaining = startedCount.decrementAndGet()
        if (remaining < 0) {
            startedCount.set(0)
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        activities.removeAll { it.get() == null || it.get() === activity }
    }

    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    private fun pruneDeadRefs() {
        activities.removeAll { it.get() == null }
    }
}

@Singleton
class CleanExitController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsDataStore: SettingsDataStore,
    private val downloadDao: DownloadDao,
    private val torrentSessionManager: TorrentSessionManager,
    private val floatingSpeedOverlayController: Lazy<FloatingSpeedOverlayController>,
    private val notifier: TransferNotifier,
    private val dispatchers: AppDispatchers
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val pendingJobLock = Any()
    private var pendingExitJob: Job? = null

    fun scheduleCleanExitAfterDrain() {
        synchronized(pendingJobLock) {
            pendingExitJob?.cancel()
            pendingExitJob = scope.launch {
                delay(SETTLE_DELAY_MS)
                executeIfEligible()
            }
        }
    }

    private suspend fun executeIfEligible() {
        val appSettings = runCatching { settingsDataStore.settings.first() }.getOrNull() ?: return
        if (!appSettings.autoCloseOnComplete) return

        val now = System.currentTimeMillis()
        val hasWork = runCatching {
            downloadDao.runnableWorkCount(now) > 0 ||
                    downloadDao.activeTransferIds().isNotEmpty() ||
                    downloadDao.pendingQueueCount() > 0
        }.getOrDefault(true)
        if (hasWork) return

        if (isUserActivelyUsingApp()) {
            RedactingLogger.d(TAG, "Clean Exit skipped: user is active in foreground")
            return
        }

        RedactingLogger.d(TAG, "Performing Clean Exit after queue completion")
        runCatching { torrentSessionManager.stopSessionIfIdle() }
        AppTaskRegistry.markNeedsOverlayRestart()
        runCatching { floatingSpeedOverlayController.get().stopForCleanExit() }
        postCleanExitNotification()

        withContext(dispatchers.main) {
            if (!isUserActivelyUsingApp()) {
                AppTaskRegistry.finishAllActivities()
            }
        }
    }

    private fun isUserActivelyUsingApp(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isScreenOn = pm?.isInteractive ?: true
        return AppTaskRegistry.isAppInForeground() && isScreenOn
    }

    private fun postCleanExitNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            notifier.ensureChannel()
            val notification = NotificationCompat.Builder(context, TransferNotifier.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(R.string.notif_clean_exit_title))
                .setContentText(context.getString(R.string.notif_clean_exit_body))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(TransferNotifier.NOTIFICATION_ID + 3, notification)
        }
    }

    private companion object {
        const val TAG = "CleanExit"
        const val SETTLE_DELAY_MS = 2_500L
    }
}
