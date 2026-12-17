package com.udm.download

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.udm.R
import com.udm.common.*
import com.udm.data.DownloadDao
import com.udm.data.HostLauncherRegistry
import com.udm.data.SettingsDataStore
import com.udm.network.ConnectivityObserver
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Calendar
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SmartScheduleController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsDataStore,
    private val downloadDao: DownloadDao,
    private val activeCalls: ActiveTransferRegistry,
    private val hostLauncher: HostLauncherRegistry,
    private val connectivity: ConnectivityObserver,
    dispatchers: AppDispatchers
) {
    companion object {
        private const val TAG = "SmartSchedule"
        const val ACTION_WINDOW_START = "com.udm.ACTION_SMART_SCHEDULE_START"
        const val ACTION_WINDOW_END = "com.udm.ACTION_SMART_SCHEDULE_END"
        private const val REQ_START = 8101
        private const val REQ_END = 8102
        private const val EARLY_ALARM_TOLERANCE_MS = 5_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val transitionMutex = Mutex()

    private val _windowClosedSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val windowClosedSignal: SharedFlow<Unit> = _windowClosedSignal.asSharedFlow()

    fun isWithinWindow(
        nowMs: Long,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        val startMin = startHour.coerceIn(0, 23) * 60 + startMinute.coerceIn(0, 59)
        val endMin = endHour.coerceIn(0, 23) * 60 + endMinute.coerceIn(0, 59)
        if (startMin == endMin) return true

        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (startMin < endMin) {
            nowMin in startMin until endMin
        } else {
            nowMin >= startMin || nowMin < endMin
        }
    }

    fun nextOccurrenceMillis(
        nowMs: Long,
        hour: Int,
        minute: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // Guard against immediate re-fire if AlarmManager wakes a few milliseconds early/on boundary.
        if (cal.timeInMillis <= nowMs + 2_000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    suspend fun isAllowedNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        val s = settings.settings.first()
        if (!s.smartScheduleEnabled) return true
        return isWithinWindow(
            nowMs = nowMs,
            startHour = s.smartScheduleStartHour,
            startMinute = s.smartScheduleStartMinute,
            endHour = s.smartScheduleEndHour,
            endMinute = s.smartScheduleEndMinute
        )
    }

    fun canScheduleExactAlarms(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return am.canScheduleExactAlarms()
    }

    fun rescheduleAllAsync() {
        scope.launch { rescheduleAll() }
    }

    suspend fun rescheduleAll() {
        val s = settings.settings.first()
        cancelAllAlarms()
        if (!s.smartScheduleEnabled) return

        val startMin = s.smartScheduleStartHour * 60 + s.smartScheduleStartMinute
        val endMin = s.smartScheduleEndHour * 60 + s.smartScheduleEndMinute
        if (startMin == endMin) return

        val now = System.currentTimeMillis()
        val nextStart = nextOccurrenceMillis(now, s.smartScheduleStartHour, s.smartScheduleStartMinute)
        val nextEnd = nextOccurrenceMillis(now, s.smartScheduleEndHour, s.smartScheduleEndMinute)

        scheduleAlarm(ACTION_WINDOW_START, REQ_START, nextStart)
        scheduleAlarm(ACTION_WINDOW_END, REQ_END, nextEnd)
    }

    suspend fun onScheduleSettingsChanged() = transitionMutex.withLock {
        val s = settings.settings.first()
        rescheduleAll()

        if (!s.smartScheduleEnabled) {
            downloadDao.convertSchedulePausedToUser()
            return@withLock
        }

        val inside = isWithinWindow(
            nowMs = System.currentTimeMillis(),
            startHour = s.smartScheduleStartHour,
            startMinute = s.smartScheduleStartMinute,
            endHour = s.smartScheduleEndHour,
            endMinute = s.smartScheduleEndMinute
        )
        if (!inside) {
            pauseAllForOutsideWindow()
        }
    }

    suspend fun onWindowStart() = transitionMutex.withLock {
        val s = settings.settings.first()
        if (!s.smartScheduleEnabled) {
            cancelAllAlarms()
            return@withLock
        }

        val now = System.currentTimeMillis()
        val insideNow = isWithinWindow(
            nowMs = now,
            startHour = s.smartScheduleStartHour,
            startMinute = s.smartScheduleStartMinute,
            endHour = s.smartScheduleEndHour,
            endMinute = s.smartScheduleEndMinute
        )
        if (!insideNow) {
            val insideSoon = isWithinWindow(
                nowMs = now + EARLY_ALARM_TOLERANCE_MS,
                startHour = s.smartScheduleStartHour,
                startMinute = s.smartScheduleStartMinute,
                endHour = s.smartScheduleEndHour,
                endMinute = s.smartScheduleEndMinute
            )
            if (insideSoon) {
                val targetStart = Calendar.getInstance().apply {
                    timeInMillis = now
                    set(Calendar.HOUR_OF_DAY, s.smartScheduleStartHour)
                    set(Calendar.MINUTE, s.smartScheduleStartMinute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                val waitMs = (targetStart - now).coerceIn(0L, EARLY_ALARM_TOLERANCE_MS)
                if (waitMs > 0L) delay(waitMs + 50L)
            }
        }

        rescheduleAll()

        if (!isAllowedNow()) return@withLock
        val resumed = downloadDao.resumePausedByReason(PauseReason.SCHEDULE_WINDOW)
        val hasRunnable = resumed > 0 || downloadDao.runnableWorkCount(System.currentTimeMillis()) > 0
        if (hasRunnable && connectivity.isAllowedByPolicy(s.wifiOnlyEnabled)) {
            hostLauncher.ensureHostRunning()
        }
    }

    suspend fun onWindowEnd() = transitionMutex.withLock {
        val s = settings.settings.first()
        if (!s.smartScheduleEnabled) {
            cancelAllAlarms()
            return@withLock
        }

        rescheduleAll()
        if (!isAllowedNow(System.currentTimeMillis() + EARLY_ALARM_TOLERANCE_MS)) {
            pauseAllForOutsideWindow()
        }
    }

    fun onQueueCompleted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        runCatching {
            TransferNotifier(context).ensureChannel()
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent()
            val contentPi = PendingIntent.getActivity(
                context,
                8103,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, TransferNotifier.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(R.string.notif_schedule_queue_done_title))
                .setContentText(context.getString(R.string.notif_schedule_queue_done_body))
                .setAutoCancel(true)
                .setContentIntent(contentPi)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(TransferNotifier.NOTIFICATION_ID + 2, notification)
        }
    }

    private suspend fun pauseAllForOutsideWindow() {
        downloadDao.pauseAllQueuedWithReason(PauseReason.SCHEDULE_WINDOW)
        _windowClosedSignal.tryEmit(Unit)
        downloadDao.activeTransferIds().forEach { id ->
            activeCalls.cancelAll(id)
        }
    }

    private fun scheduleAlarm(action: String, requestCode: Int, triggerAtMillis: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = alarmPendingIntent(action, requestCode)
        runCatching {
            val useExact = canScheduleExactAlarms()
            when {
                useExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                useExact ->
                    am.setExact(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                else ->
                    am.set(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            }
        }.onFailure { err ->
            RedactingLogger.w(TAG, "Alarm schedule failed for $action: ${err.javaClass.simpleName}")
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                }
            }
        }
    }

    private fun cancelAllAlarms() {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(alarmPendingIntent(ACTION_WINDOW_START, REQ_START)) }
        runCatching { am.cancel(alarmPendingIntent(ACTION_WINDOW_END, REQ_END)) }
    }

    private fun alarmPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, SmartScheduleReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

class SmartScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != SmartScheduleController.ACTION_WINDOW_START &&
            action != SmartScheduleController.ACTION_WINDOW_END
        ) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val ep = EntryPointAccessors.fromApplication(appContext, WorkerEntryPoint::class.java)
                val controller = ep.smartScheduleController()
                when (action) {
                    SmartScheduleController.ACTION_WINDOW_START -> controller.onWindowStart()
                    SmartScheduleController.ACTION_WINDOW_END -> controller.onWindowEnd()
                }
            } catch (t: Throwable) {
                RedactingLogger.w("SmartScheduleRx", "Receiver failed: ${t.javaClass.simpleName}")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
