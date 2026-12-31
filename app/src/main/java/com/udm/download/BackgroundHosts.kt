package com.udm.download

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.udm.ui.UdmActivity
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.work.*
import com.udm.R
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.udm.common.*
import com.udm.network.ConnectivityObserver
import com.udm.network.NativeProxyController
import com.udm.data.*
import java.util.concurrent.atomic.AtomicBoolean
import dagger.Binds
import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HostCoordinator @Inject constructor() {
    data class Host(val token: String, val host: ExecutionHost)

    private val current = AtomicReference<Host?>(null)

    fun tryAcquire(host: ExecutionHost): String? {
        val candidate = Host(UUID.randomUUID().toString(), host)
        return if (current.compareAndSet(null, candidate)) candidate.token else null
    }

    fun release(token: String) {
        val now = current.get()
        if (now != null && now.token == token) current.compareAndSet(now, null)
    }

    fun activeHost(): ExecutionHost = current.get()?.host ?: ExecutionHost.NONE
    fun isActive(): Boolean = current.get() != null
    fun ownsToken(token: String?): Boolean = token != null && current.get()?.token == token
}

@Singleton
class UidtNetworkPolicy @Inject constructor() {
    fun build(wifiOnly: Boolean): NetworkRequest =
        if (wifiOnly) {
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        } else {
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        }
}

@Singleton
class DataSyncQuotaAdvisor @Inject constructor(
    private val settings: SettingsDataStore
) {
    companion object {
        const val ADVISORY_LIMIT_MS = 6L * 60L * 60L * 1000L
        const val WINDOW_MS = 24L * 60L * 60L * 1000L
    }

    enum class Decision {
        ALLOW_FGS_ATTEMPT,
        DEFER
    }

    suspend fun decision(nowMs: Long): Decision {
        val quota = settings.fgsQuota.first()
        if (quota.windowStart <= 0L) return Decision.ALLOW_FGS_ATTEMPT
        if (nowMs - quota.windowStart >= WINDOW_MS) return Decision.ALLOW_FGS_ATTEMPT
        return if (quota.runtimeMs24h >= ADVISORY_LIMIT_MS) Decision.DEFER else Decision.ALLOW_FGS_ATTEMPT
    }
}

@Singleton
class QuietHoursCalculator @Inject constructor() {
    fun isQuiet(
        nowMs: Long,
        enabled: Boolean,
        startHour: Int,
        endHour: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        if (!enabled || startHour == endHour) return false
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return if (startHour < endHour) {
            hour in startHour until endHour
        } else {
            hour >= startHour || hour < endHour
        }
    }

    fun millisUntilEnd(
        nowMs: Long,
        enabled: Boolean,
        startHour: Int,
        endHour: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        if (!isQuiet(nowMs, enabled, startHour, endHour, timeZone)) return 0L
        val end = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, endHour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (end.timeInMillis <= nowMs) {
            end.add(Calendar.DAY_OF_YEAR, 1)
        }
        return end.timeInMillis - nowMs
    }
}

@Singleton
class SchedulingGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsDataStore,
    private val quietHoursCalculator: QuietHoursCalculator,
    dispatchers: AppDispatchers
) {
    companion object {
        const val UNIQUE_ORCHESTRATION = "tylos_orchestration"
        const val UNIQUE_DEFERRED_PROMPT = "tylos_deferred_prompt"
    }

    private val workManager get() = WorkManager.getInstance(context)
    private val gatewayScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    fun enqueueDeferredOrchestration(
        delayMs: Long = 0L,
        replaceExisting: Boolean = delayMs > 0L
    ) {
        gatewayScope.launch {
            enqueueDeferredOrchestrationSuspend(delayMs, replaceExisting)
        }
    }

    suspend fun enqueueDeferredOrchestrationSuspend(
        delayMs: Long = 0L,
        replaceExisting: Boolean = delayMs > 0L
    ) {
        val appSettings = settings.settings.first()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (appSettings.wifiOnlyEnabled) androidx.work.NetworkType.UNMETERED
                else androidx.work.NetworkType.CONNECTED
            )
            .apply {
                if (appSettings.pauseBelowBatteryPercent > 0) setRequiresBatteryNotLow(true)
            }
            .build()

        val request = OneTimeWorkRequestBuilder<OrchestrationWorker>()
            .setConstraints(constraints)
            .apply {
                if (delayMs > 0L) {
                    setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                }
            }
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .build()

        val policy = if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        workManager.enqueueUniqueWork(
            UNIQUE_ORCHESTRATION,
            policy,
            request
        )
    }

    fun enqueueModeBPrompt(delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<DeferredPromptWorker>()
            .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .build()
        workManager.enqueueUniqueWork(
            UNIQUE_DEFERRED_PROMPT,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun enqueueTransferPrompt() {
        enqueueModeBPrompt(0L)
    }

    suspend fun schedule(delayMs: Long) {
        val safeDelay = delayMs.coerceAtLeast(0L)
        val appSettings = settings.settings.first()
        when (appSettings.scheduleMode) {
            ScheduleMode.AUTO_CONSTRAINED -> {
                val targetTime = System.currentTimeMillis() + safeDelay
                val quietExtra = quietHoursCalculator.millisUntilEnd(
                    nowMs = targetTime,
                    enabled = appSettings.quietHoursEnabled,
                    startHour = appSettings.quietHoursStartHour,
                    endHour = appSettings.quietHoursEndHour
                )
                enqueueDeferredOrchestrationSuspend(
                    delayMs = safeDelay + quietExtra,
                    replaceExisting = true
                )
            }
            ScheduleMode.PROMPT_NOTIFICATION -> enqueueModeBPrompt(safeDelay)
        }
    }
}
@Singleton
class NotificationStateProvider @Inject constructor(
    private val downloadDao: DownloadDao,
    private val aggregator: ProgressAggregator
) {
    fun stream(): Flow<TransferNotificationState> = flow {
        var lastEmitElapsedMs = 0L
        var lastSignature: String? = null
        combine(
            downloadDao.observeHostVisible(),
            aggregator.liveSpeeds,
            aggregator.liveBytes
        ) { rows, rates, bytesMap ->
            val items = rows.map { row ->
                val effectiveBytes = if (row.status == DownloadStatus.ACTIVE) {
                    maxOf(row.downloadedBytes, bytesMap[row.id] ?: 0L)
                } else {
                    row.downloadedBytes
                }
                TransferNotificationState.Item(
                    downloadId = row.id,
                    displayName = row.fileName,
                    status = row.status,
                    downloadedBytes = effectiveBytes,
                    totalBytes = row.totalBytes,
                    bytesPerSecond = rates[row.id] ?: 0L,
                    finalizationState = row.finalizationState
                )
            }
            TransferNotificationState(
                activeCount = rows.count {
                    it.status == DownloadStatus.ACTIVE ||
                            it.status == DownloadStatus.VERIFYING ||
                            it.status == DownloadStatus.PUBLISHING
                },
                totalBytesPerSecond = rates.values.sum(),
                isFinalizing = rows.any { it.finalizationState == FinalizationState.PUBLISHING },
                items = items
            )
        }.conflate().collect { state ->
            val signature = buildString {
                append(state.activeCount)
                append('|')
                append(state.isFinalizing)
                for (item in state.items) {
                    append('|')
                    append(item.downloadId)
                    append(':')
                    append(item.status.ordinal)
                }
            }
            val now = SystemClock.elapsedRealtime()
            val structuralChange = signature != lastSignature
            if (structuralChange || (now - lastEmitElapsedMs) >= MIN_NOTIFY_INTERVAL_MS) {
                lastSignature = signature
                lastEmitElapsedMs = now
                emit(state)
            }
        }
    }

    private companion object {
        const val MIN_NOTIFY_INTERVAL_MS = 1_000L
    }
}

@Singleton
class TransferNotifier @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val CHANNEL_ID = "tylos_transfers"
        const val NOTIFICATION_ID = 0x5544
        const val ACTION_COMMAND = "com.udm.ACTION_TRANSFER_CMD"
        const val EXTRA_DOWNLOAD_ID = "download_id"
        const val EXTRA_ACTION = "cmd"
    }

    fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    fun buildInitial(): Notification {
        ensureChannel()
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notif_preparing))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentIntent())
            .build()
    }

    fun build(state: TransferNotificationState): Notification {
        ensureChannel()
        val locale = ContextLocale.of(context)

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(state.activeCount > 0)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentIntent())

        val primaryItem = state.items.firstOrNull {
            it.status == DownloadStatus.ACTIVE ||
                    it.status == DownloadStatus.VERIFYING ||
                    it.status == DownloadStatus.PUBLISHING
        } ?: state.items.firstOrNull()

        if (state.activeCount <= 1 && primaryItem != null) {
            val item = primaryItem
            builder.setContentTitle(BidiText.auto(item.displayName))
            builder.setContentText(line(item, locale))
            if (item.isIndeterminate) {
                builder.setProgress(0, 0, true)
            } else {
                builder.setProgress(1000, (item.progressFraction * 1000).toInt(), false)
            }
            addActionsFor(builder, item.downloadId, item.status)
        } else {
            builder.setContentTitle(
                context.getString(R.string.notif_summary_title, state.activeCount)
            )
            builder.setContentText(
                SpeedFormat.format(state.totalBytesPerSecond, locale)
            )
            val inbox = NotificationCompat.InboxStyle()
            state.items.take(6).forEach {
                inbox.addLine("${BidiText.auto(it.displayName)}  ${line(it, locale)}")
            }
            builder.setStyle(inbox)
            builder.addAction(
                0,
                context.getString(R.string.notif_pause_all),
                commandIntent(-1L, RequestedAction.PAUSE)
            )
        }

        if (state.isFinalizing) {
            builder.setContentText(context.getString(R.string.notif_finalizing))
        }
        return builder.build()
    }

    private fun line(item: TransferNotificationState.Item, locale: Locale): String {
        val progress = ByteFormat.formatProgress(item.downloadedBytes, item.totalBytes, locale)
        val speed = SpeedFormat.formatOrNull(item.bytesPerSecond, locale)
        return if (speed == null) progress else context.getString(
            R.string.notif_progress_speed,
            progress,
            speed
        )
    }

    private fun addActionsFor(builder: NotificationCompat.Builder, id: Long, status: DownloadStatus) {
        when (status) {
            DownloadStatus.ACTIVE, DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING ->
                builder.addAction(0, context.getString(R.string.notif_action_pause), commandIntent(id, RequestedAction.PAUSE))
            DownloadStatus.PAUSED ->
                builder.addAction(0, context.getString(R.string.notif_action_resume), commandIntent(id, RequestedAction.RESUME))
            DownloadStatus.FAILED ->
                builder.addAction(0, context.getString(R.string.notif_action_retry), commandIntent(id, RequestedAction.RETRY))
            else -> Unit
        }
        builder.addAction(0, context.getString(R.string.notif_action_cancel), commandIntent(id, RequestedAction.CANCEL))
    }

    private fun commandIntent(downloadId: Long, action: RequestedAction): PendingIntent {
        val intent = Intent(context, TransferActionReceiver::class.java).apply {
            this.action = ACTION_COMMAND
            putExtra(EXTRA_DOWNLOAD_ID, downloadId)
            putExtra(EXTRA_ACTION, action.name)
        }
        val reqCode = (downloadId.toInt() * 31) xor action.ordinal
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, reqCode, intent, flags)
    }

    private fun contentIntent(): PendingIntent {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent()
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, 0, launch, flags)
    }
}

@Singleton
class NotificationCommandExecutor @Inject constructor(
    private val downloadDao: DownloadDao,
    private val repository: DownloadRepository
) {
    suspend fun execute(downloadId: Long, action: RequestedAction) {
        if (downloadId >= 0L) {
            apply(downloadId, action)
            return
        }
        downloadDao.commandableRows()
            .filter { row -> actionApplies(row.status, action) }
            .forEach { row -> apply(row.id, action) }
    }

    private fun actionApplies(status: DownloadStatus, action: RequestedAction): Boolean = when (action) {
        RequestedAction.PAUSE ->
            status == DownloadStatus.ACTIVE ||
                    status == DownloadStatus.VERIFYING ||
                    status == DownloadStatus.PUBLISHING
        RequestedAction.RESUME, RequestedAction.START ->
            status == DownloadStatus.PAUSED || status == DownloadStatus.QUEUED
        RequestedAction.RETRY, RequestedAction.REVALIDATE, RequestedAction.RESTART ->
            status == DownloadStatus.FAILED || status == DownloadStatus.PAUSED
        RequestedAction.CANCEL -> !status.isTerminal
        RequestedAction.NONE -> false
    }

    private suspend fun apply(id: Long, action: RequestedAction) {
        when (action) {
            RequestedAction.PAUSE -> repository.pause(id)
            RequestedAction.RESUME -> repository.resume(id)
            RequestedAction.CANCEL -> repository.cancel(id)
            RequestedAction.RETRY -> repository.retry(id)
            RequestedAction.START -> repository.start(id)
            RequestedAction.REVALIDATE -> repository.revalidate(id)
            RequestedAction.RESTART -> repository.restart(id)
            RequestedAction.NONE -> Unit
        }
    }
}

class TransferActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(TransferNotifier.EXTRA_DOWNLOAD_ID, Long.MIN_VALUE)
        val cmdName = intent.getStringExtra(TransferNotifier.EXTRA_ACTION) ?: return
        if (id == Long.MIN_VALUE) return
        val action = runCatching { RequestedAction.valueOf(cmdName) }.getOrNull() ?: return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val ep = EntryPointAccessors.fromApplication(appContext, WorkerEntryPoint::class.java)
                ep.commandExecutor().execute(id, action)
            } catch (_: Throwable) {
                val work = OneTimeWorkRequestBuilder<CommandWorker>()
                    .setInputData(
                        workDataOf(
                            CommandWorker.KEY_ID to id,
                            CommandWorker.KEY_ACTION to cmdName
                        )
                    )
                    .build()
                WorkManager.getInstance(appContext).enqueue(work)
            } finally {
                pendingResult.finish()
            }
        }
    }
}

class CommandWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    companion object {
        const val KEY_ID = "id"
        const val KEY_ACTION = "action"
    }

    override suspend fun doWork(): Result {
        val id = inputData.getLong(KEY_ID, Long.MIN_VALUE)
        if (id == Long.MIN_VALUE) return Result.failure()
        val actionName = inputData.getString(KEY_ACTION) ?: return Result.failure()
        val action = runCatching { RequestedAction.valueOf(actionName) }.getOrNull() ?: return Result.failure()

        val ep = EntryPointAccessors.fromApplication(applicationContext, WorkerEntryPoint::class.java)
        ep.commandExecutor().execute(id, action)
        return Result.success()
    }
}
@OptIn(FlowPreview::class)
@Singleton
class QueueCoordinator @Inject constructor(
    private val downloadDao: DownloadDao,
    private val settings: SettingsDataStore,
    private val engine: DownloadEngine,
    private val reconciler: StartupReconciler,
    private val aggregator: ProgressAggregator,
    private val quietHoursCalculator: QuietHoursCalculator,
    private val schedulingGateway: SchedulingGateway,
    private val dataQuotaManager: DataQuotaManager,
    private val smartScheduleController: SmartScheduleController,
    private val batteryGuard: BatteryGuard,
    private val nativeProxyController: NativeProxyController,
    private val queueWakeSignal: QueueWakeSignal,
    private val connectivity: ConnectivityObserver,
    private val torrentDao: TorrentDao,
    private val cleanExitController: CleanExitController,
    private val dispatchers: AppDispatchers
) {
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val networkResumeScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    init {
        networkResumeScope.launch {
            connectivity.observe().debounce(3_000L).collect { snapshot ->
                if (!snapshot.isConnected) return@collect
                if (batteryGuard.belowThreshold.value) return@collect
                val appSettings = settings.settings.first()
                nativeProxyController.configure(appSettings)
                if (appSettings.wifiOnlyEnabled && !snapshot.isWifi) return@collect
                val scheduleAllowedNow = smartScheduleController.isAllowedNow()
                dataQuotaManager.ensureInitialized()
                if (dataQuotaManager.isExceededForCurrentNetwork()) return@collect
                val pausedRows = downloadDao.pausedRowsByReason(PauseReason.NETWORK)
                val eligibleIds = pausedRows.mapNotNull { row ->
                    if (!scheduleAllowedNow && !row.manualOverride) return@mapNotNull null
                    val torrentTask = torrentDao.getByDownloadId(row.id)
                    val profileWifiOnly = nativeProxyController.siteProfile(row.host)?.wifiOnly == true
                    val wifiOnly = (torrentTask?.wifiOnlyOverride
                        ?: (appSettings.wifiOnlyEnabled || (torrentTask != null && appSettings.torrentWifiOnly))) ||
                            profileWifiOnly
                    row.id.takeIf { !wifiOnly || snapshot.isWifi }
                }
                var resumed = 0
                eligibleIds.chunked(500).forEach { chunk ->
                    resumed += downloadDao.resumePausedByIds(chunk, PauseReason.NETWORK)
                }
                if (resumed > 0) {
                    queueWakeSignal.notifyQueueChanged()
                    schedulingGateway.enqueueDeferredOrchestrationSuspend()
                }
            }
        }
    }
    data class Outcome(
        val moreWorkRemains: Boolean,
        val blockedByPolicy: Boolean = false,
        val blockedByQuota: Boolean = false
    )
    suspend fun drainQueue(
        scope: CoroutineScope,
        hostType: ExecutionHost
    ): Outcome {
        reconciler.reconcile()
        dataQuotaManager.ensureInitialized()
        var lastReconcileAt = SystemClock.elapsedRealtime()
        var deferredByQuietHours = false
        var pausedByQuota = false
        var pausedBySchedule = false
        val jobOutcomes = ConcurrentHashMap<Long, DownloadEngine.Result>()

        while (scope.isActive) {
            activeJobs.entries.removeIf { !it.value.isActive }

            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastReconcileAt >= 15_000L) {
                reconciler.reconcile()
                lastReconcileAt = nowElapsed
            }

            downloadDao.pendingStopCommandIds().forEach { id ->
                if (!activeJobs.containsKey(id)) {
                    engine.processOrphanedCommand(id)
                }
            }

            val now = System.currentTimeMillis()
            val appSettings = settings.settings.first()
            val quietDelay = quietHoursCalculator.millisUntilEnd(
                nowMs = now,
                enabled = appSettings.quietHoursEnabled,
                startHour = appSettings.quietHoursStartHour,
                endHour = appSettings.quietHoursEndHour
            )
            val scheduleAllowed = !appSettings.smartScheduleEnabled || smartScheduleController.isWithinWindow(
                nowMs = now,
                startHour = appSettings.smartScheduleStartHour,
                startMinute = appSettings.smartScheduleStartMinute,
                endHour = appSettings.smartScheduleEndHour,
                endMinute = appSettings.smartScheduleEndMinute
            )

            val hasManualOverrideWork = downloadDao.manualOverrideRunnableCount(now) > 0
            if (!scheduleAllowed) {
                downloadDao.pauseNonManualQueuedForSchedule()
                if (!hasManualOverrideWork && activeJobs.isEmpty()) {
                    pausedBySchedule = true
                    break
                }
                pausedBySchedule = !hasManualOverrideWork
            } else {
                pausedBySchedule = false
            }

            if (dataQuotaManager.isExceededForCurrentNetwork()) {
                pausedByQuota = true
                downloadDao.pauseAllQueuedWithReason(PauseReason.QUOTA_EXCEEDED)
                if (activeJobs.isEmpty()) break
                queueWakeSignal.awaitWakeOrTimeout(500L)
                continue
            } else {
                pausedByQuota = false
            }

            val slots = (appSettings.maxConcurrentDownloads - activeJobs.size).coerceAtLeast(0)
            if (slots > 0) {
                val candidates = if (!scheduleAllowed) {
                    downloadDao.nextManualOverrideDispatchable(now, slots)
                } else {
                    downloadDao.nextDispatchable(now, slots)
                }
                for (item in candidates) {
                    val isScheduledAuto = item.scheduledAt != null &&
                            item.scheduleMode == ScheduleMode.AUTO_CONSTRAINED
                    if (quietDelay > 0L && isScheduledAuto) {
                        if (!deferredByQuietHours) {
                            deferredByQuietHours = true
                            schedulingGateway.enqueueDeferredOrchestrationSuspend(
                                delayMs = quietDelay,
                                replaceExisting = true
                            )
                        }
                        continue
                    }
                    if (!activeJobs.containsKey(item.id)) {
                        val job = scope.launch(dispatchers.transfer, start = CoroutineStart.LAZY) {
                            try {
                                val res = engine.execute(item.id, hostType)
                                if (res != DownloadEngine.Result.SKIPPED && res != DownloadEngine.Result.LOST_LEASE) {
                                    jobOutcomes[item.id] = res
                                }
                            } catch (t: Throwable) {
                                jobOutcomes[item.id] = DownloadEngine.Result.FAILED
                                RedactingLogger.w("QueueCoord", "Engine threw for ${item.id}: ${t.javaClass.simpleName}")
                            } finally {
                                activeJobs.remove(item.id)
                                queueWakeSignal.notifyQueueChanged()
                            }
                        }
                        activeJobs[item.id] = job
                        job.invokeOnCompletion {
                            activeJobs.remove(item.id, job)
                            queueWakeSignal.notifyQueueChanged()
                        }
                        job.start()
                    }
                }
            }

            if (activeJobs.isEmpty()) {
                if (deferredByQuietHours) break
                var remaining = downloadDao.runnableWorkCount(System.currentTimeMillis())
                if (remaining > 0) {
                    reconciler.reconcile()
                    lastReconcileAt = SystemClock.elapsedRealtime()
                    remaining = downloadDao.runnableWorkCount(System.currentTimeMillis())
                }
                if (remaining == 0 && downloadDao.activeTransferIds().isEmpty()) {
                    val hasCompleted = jobOutcomes.values.any { it == DownloadEngine.Result.COMPLETED }
                    val allFinishedCleanly = jobOutcomes.values.none {
                        it == DownloadEngine.Result.PAUSED || it == DownloadEngine.Result.FAILED
                    }
                    if (hasCompleted && allFinishedCleanly && downloadDao.pendingQueueCount() == 0) {
                        if (appSettings.smartScheduleEnabled && appSettings.smartScheduleStopAfterQueue) {
                            smartScheduleController.onQueueCompleted()
                        }
                        if (appSettings.autoCloseOnComplete) {
                            cleanExitController.scheduleCleanExitAfterDrain()
                        }
                    }
                    break
                }
            }
            queueWakeSignal.awaitWakeOrTimeout(1_500L)
        }
        val blockedByPolicy = deferredByQuietHours || pausedByQuota || pausedBySchedule
        val remains = !blockedByPolicy &&
                (downloadDao.runnableWorkCount(System.currentTimeMillis()) > 0 || activeJobs.isNotEmpty())
        return Outcome(
            moreWorkRemains = remains,
            blockedByPolicy = blockedByPolicy,
            blockedByQuota = pausedByQuota
        )
    }
    suspend fun stopAndFlush(): Boolean {
        val snapshot = activeJobs.values.toList()
        snapshot.forEach { it.cancel() }
        snapshot.forEach { job -> runCatching { job.join() } }
        activeJobs.clear()
        aggregator.flushOnce()
        return downloadDao.runnableWorkCount(System.currentTimeMillis()) > 0
    }
}

@AndroidEntryPoint
class TransferForegroundService : Service() {
    @Inject lateinit var hostCoordinator: HostCoordinator
    @Inject lateinit var coordinator: QueueCoordinator
    @Inject lateinit var downloadDao: DownloadDao
    @Inject lateinit var hostLauncher: TransferHostLauncher
    @Inject lateinit var notifier: TransferNotifier
    @Inject lateinit var stateProvider: NotificationStateProvider
    @Inject lateinit var settings: SettingsDataStore
    @Inject lateinit var scheduling: SchedulingGateway
    @Inject lateinit var dispatchers: AppDispatchers
    private var serviceScope: CoroutineScope? = null
    private var hostToken: String? = null
    private var mainJob: Job? = null
    private var notifJob: Job? = null
    private var startedAtMillis: Long = 0L
    private val powerLockGuard = Any()
    private val notifGuard = Any()
    private val notificationsActive = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastWakeAcquireElapsed: Long = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        notifier.ensureChannel()
        if (hostToken != null && mainJob?.isActive == true) {
            RedactingLogger.d(TAG, "TransferFGS already active; ignoring duplicate start")
            return START_NOT_STICKY
        }

        if (!startAsForeground(notifier.buildInitial(), startId)) {
            return START_NOT_STICKY
        }

        val token = hostCoordinator.tryAcquire(ExecutionHost.FOREGROUND_SERVICE)
        if (token == null) {
            RedactingLogger.d(TAG, "Another host active; FGS stops cleanly")
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        hostToken = token
        notificationsActive.set(true)
        startedAtMillis = System.currentTimeMillis()

        val cs = CoroutineScope(SupervisorJob() + dispatchers.io)
        serviceScope = cs

        notifJob = stateProvider.stream()
            .onEach { state ->
                if (!notificationsActive.get() || hostToken == null) {
                    releaseTransferLocks()
                    return@onEach
                }
                if (state.activeCount > 0) {
                    acquireTransferLocks()
                } else {
                    releaseTransferLocks()
                }
                synchronized(notifGuard) {
                    if (!notificationsActive.get() || hostToken == null) return@synchronized
                    runCatching {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        if (state.activeCount > 0 && state.items.isNotEmpty()) {
                            nm.notify(TransferNotifier.NOTIFICATION_ID, notifier.build(state))
                        }
                    }
                }
            }
            .launchIn(cs)

        mainJob = cs.launch {
            val outcome = try {
                coordinator.drainQueue(cs, ExecutionHost.FOREGROUND_SERVICE)
            } finally {
                releaseTransferLocks()
            }
            recordRuntime()
            notificationsActive.set(false)
            notifJob?.cancelAndJoin()
            hostCoordinator.release(token)
            hostToken = null
            val nowMs = System.currentTimeMillis()
            val hasPendingWork = outcome.moreWorkRemains || (
                    if (outcome.blockedByPolicy) {
                        !outcome.blockedByQuota &&
                                runCatching { downloadDao.manualOverrideRunnableCount(nowMs) > 0 }.getOrDefault(false)
                    } else {
                        runCatching { downloadDao.runnableWorkCount(nowMs) > 0 }.getOrDefault(false)
                    }
                    )
            synchronized(notifGuard) {
                ServiceCompat.stopForeground(this@TransferForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                runCatching {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(TransferNotifier.NOTIFICATION_ID)
                }
            }
            stopSelf(startId)
            if (hasPendingWork) {
                runCatching { hostLauncher.ensureHostRunning() }
            }
        }
        return START_NOT_STICKY
    }
    private fun startAsForeground(notification: Notification, startId: Int): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    TransferNotifier.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(TransferNotifier.NOTIFICATION_ID, notification)
            }
            true
        }.getOrElse {
            RedactingLogger.w(TAG, "startForeground failed: ${it.javaClass.simpleName}; deferring")
            hostToken?.let { t -> hostCoordinator.release(t) }
            hostToken = null
            scheduling.enqueueDeferredOrchestration()
            stopSelf(startId)
            false
        }
    }

    override fun onTimeout(startId: Int) {
        handleTimeout(startId)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout(startId)
    }

    private fun handleTimeout(startId: Int) {
        val startedNs = SystemClock.elapsedRealtimeNanos()
        runBlocking(dispatchers.io) {
            withTimeoutOrNull(450L) {
                coordinator.stopAndFlush()
                recordRuntime()
            }
        }
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000L
        if (elapsedMs >= 500L) {
            RedactingLogger.w(TAG, "Checkpoint exceeded 500ms: ${elapsedMs}ms")
        }
        releaseTransferLocks()
        notificationsActive.set(false)
        notifJob?.cancel()
        mainJob?.cancel()
        serviceScope?.cancel()
        hostToken?.let { hostCoordinator.release(it) }
        hostToken = null

        scheduling.enqueueDeferredOrchestration()
        synchronized(notifGuard) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            runCatching {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(TransferNotifier.NOTIFICATION_ID)
            }
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        notificationsActive.set(false)
        releaseTransferLocks()
        notifJob?.cancel()
        hostToken?.let { hostCoordinator.release(it) }
        hostToken = null
        serviceScope?.cancel()
        synchronized(notifGuard) {
            runCatching {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(TransferNotifier.NOTIFICATION_ID)
            }
        }
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireTransferLocks() {
        synchronized(powerLockGuard) {
            val now = SystemClock.elapsedRealtime()
            runCatching {
                val wl = wakeLock ?: (applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wakeLock = it }
                if (wl != null && (!wl.isHeld || now - lastWakeAcquireElapsed >= WAKE_LOCK_REFRESH_MS)) {
                    wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                    lastWakeAcquireElapsed = now
                }
            }.onFailure {
                RedactingLogger.w(TAG, "WakeLock acquire skipped: ${it.javaClass.simpleName}")
            }

            runCatching {
                val wifi = wifiLock ?: createWifiLock()?.also { wifiLock = it }
                if (wifi != null && !wifi.isHeld) {
                    wifi.acquire()
                }
            }.onFailure {
                RedactingLogger.w(TAG, "WifiLock acquire skipped: ${it.javaClass.simpleName}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun createWifiLock(): WifiManager.WifiLock? {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        return wm.createWifiLock(mode, WIFI_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
    }

    private fun releaseTransferLocks() {
        synchronized(powerLockGuard) {
            lastWakeAcquireElapsed = 0L
            runCatching {
                wakeLock?.takeIf { it.isHeld }?.release()
            }.onFailure {
                RedactingLogger.w(TAG, "WakeLock release failed: ${it.javaClass.simpleName}")
            }
            runCatching {
                wifiLock?.takeIf { it.isHeld }?.release()
            }.onFailure {
                RedactingLogger.w(TAG, "WifiLock release failed: ${it.javaClass.simpleName}")
            }
        }
    }

    private suspend fun recordRuntime() {
        val elapsed = System.currentTimeMillis() - startedAtMillis
        if (elapsed > 0L) {
            runCatching { settings.recordDataSyncUsage(elapsed, System.currentTimeMillis()) }
        }
    }

    private companion object {
        const val TAG = "TransferFGS"
        const val WAKE_LOCK_TAG = "Tylos:TransferWakeLock"
        const val WIFI_LOCK_TAG = "Tylos:TransferWifiLock"
        const val WAKE_LOCK_TIMEOUT_MS = 60L * 60L * 1000L
        const val WAKE_LOCK_REFRESH_MS = 30L * 60L * 1000L
    }
}
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
@AndroidEntryPoint
class TransferJobService : JobService() {
    @Inject lateinit var hostCoordinator: HostCoordinator
    @Inject lateinit var coordinator: QueueCoordinator
    @Inject lateinit var downloadDao: DownloadDao
    @Inject lateinit var hostLauncher: TransferHostLauncher
    @Inject lateinit var notifier: TransferNotifier
    @Inject lateinit var stateProvider: NotificationStateProvider
    @Inject lateinit var dispatchers: AppDispatchers
    private val notifGuard = Any()
    private val notificationsActive = AtomicBoolean(false)
    private var jobScope: CoroutineScope? = null
    private var hostToken: String? = null
    private var mainJob: Job? = null
    private var notifJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val token = hostCoordinator.tryAcquire(ExecutionHost.USER_INITIATED_JOB)
        if (token == null) {
            RedactingLogger.d(TAG, "Another host active; UIDT job yields")
            return false
        }
        hostToken = token
        notificationsActive.set(true)

        notifier.ensureChannel()
        runCatching {
            setNotification(
                params,
                TransferNotifier.NOTIFICATION_ID,
                notifier.buildInitial(),
                JOB_END_NOTIFICATION_POLICY_REMOVE
            )
        }.onFailure { RedactingLogger.w(TAG, "setNotification failed: ${it.javaClass.simpleName}") }

        val cs = CoroutineScope(SupervisorJob() + dispatchers.io)
        jobScope = cs

        notifJob = stateProvider.stream()
            .onEach { state ->
                if (!notificationsActive.get() || hostToken == null) return@onEach
                synchronized(notifGuard) {
                    if (!notificationsActive.get() || hostToken == null) return@synchronized
                    runCatching {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        if (state.activeCount == 0 && state.items.isEmpty()) {
                            nm.cancel(TransferNotifier.NOTIFICATION_ID)
                        } else if (state.activeCount > 0 && state.items.isNotEmpty()) {
                            setNotification(
                                params,
                                TransferNotifier.NOTIFICATION_ID,
                                notifier.build(state),
                                JOB_END_NOTIFICATION_POLICY_REMOVE
                            )
                        }
                    }
                }
            }
            .launchIn(cs)

        mainJob = cs.launch {
            val outcome = coordinator.drainQueue(cs, ExecutionHost.USER_INITIATED_JOB)
            notificationsActive.set(false)
            notifJob?.cancelAndJoin()
            hostCoordinator.release(token)
            hostToken = null
            val nowMs = System.currentTimeMillis()
            val hasPendingWork = outcome.moreWorkRemains || (
                    if (outcome.blockedByPolicy) {
                        !outcome.blockedByQuota &&
                                runCatching { downloadDao.manualOverrideRunnableCount(nowMs) > 0 }.getOrDefault(false)
                    } else {
                        runCatching { downloadDao.runnableWorkCount(nowMs) > 0 }.getOrDefault(false)
                    }
                    )
            synchronized(notifGuard) {
                runCatching {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(TransferNotifier.NOTIFICATION_ID)
                }
            }
            jobFinished(params, hasPendingWork)
            if (hasPendingWork) {
                runCatching { hostLauncher.ensureHostRunning() }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        notificationsActive.set(false)
        notifJob?.cancel()
        val workRemains = runBlocking(dispatchers.io) {
            withTimeoutOrNull(450L) {
                coordinator.stopAndFlush()
            } ?: true
        }
        mainJob?.cancel()
        jobScope?.cancel()
        hostToken?.let { hostCoordinator.release(it) }
        hostToken = null
        synchronized(notifGuard) {
            runCatching {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(TransferNotifier.NOTIFICATION_ID)
            }
        }
        return workRemains
    }
    private companion object {
        const val TAG = "UidtHost"
    }
}

@AndroidEntryPoint
class StartTransfersActivity : UdmActivity() {
    @Inject lateinit var downloadDao: DownloadDao
    @Inject lateinit var hostLauncher: TransferHostLauncher

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            downloadDao.dueQueuedRows(now).forEach { row ->
                downloadDao.requestAction(row.id, RequestedAction.START)
            }
            hostLauncher.ensureHostRunning()
            finish()
        }
    }
}

@Singleton
class TransferHostLauncherImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hostCoordinator: HostCoordinator,
    private val downloadDao: DownloadDao,
    private val settings: SettingsDataStore,
    private val uidtNetworkPolicy: UidtNetworkPolicy,
    private val quotaAdvisor: DataSyncQuotaAdvisor,
    private val scheduling: SchedulingGateway,
    registry: HostLauncherRegistry
) : TransferHostLauncher {

    companion object {
        private const val TAG = "HostLauncher"
        private const val UIDT_JOB_ID = 0x5544
    }

    init {
        registry.delegate = this
    }

    override suspend fun ensureHostRunning() {
        if (hostCoordinator.isActive()) return

        val appSettings = settings.settings.first()
        if (tryStartForegroundService()) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (scheduleUidtJob(appSettings.wifiOnlyEnabled)) {
                scheduling.enqueueDeferredOrchestrationSuspend()
                return
            }
        }
        scheduling.enqueueDeferredOrchestrationSuspend()
        scheduling.enqueueTransferPrompt()
    }

    private suspend fun tryStartForegroundService(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            quotaAdvisor.decision(System.currentTimeMillis()) == DataSyncQuotaAdvisor.Decision.DEFER
        ) {
            RedactingLogger.w(TAG, "Advisory dataSync quota reached; deferring FGS")
            return false
        }

        val intent = Intent(context, TransferForegroundService::class.java)
        return try {
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                RedactingLogger.w(TAG, "FGS start blocked in background; falling back")
            } else {
                RedactingLogger.w(TAG, "FGS start failed: ${e.javaClass.simpleName}; falling back")
            }
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun scheduleUidtJob(wifiOnly: Boolean): Boolean {
        return runCatching {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (scheduler.getPendingJob(UIDT_JOB_ID) != null) {
                scheduler.cancel(UIDT_JOB_ID)
            }

            val estimated = downloadDao.estimatedRemainingBytes()
            val unknownBytes = JobInfo.NETWORK_BYTES_UNKNOWN.toLong()
            val estimateForJob = if (estimated > 0L) estimated else unknownBytes

            val jobInfo = JobInfo.Builder(
                UIDT_JOB_ID,
                ComponentName(context, TransferJobService::class.java)
            )
                .setUserInitiated(true)
                .setRequiredNetwork(uidtNetworkPolicy.build(wifiOnly))
                .setEstimatedNetworkBytes(estimateForJob, unknownBytes)
                .build()

            scheduler.schedule(jobInfo) == JobScheduler.RESULT_SUCCESS
        }.onFailure {
            RedactingLogger.w(TAG, "UIDT schedule threw: ${it.javaClass.simpleName}")
        }.getOrDefault(false)
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DownloadBindingModule {
    @Binds
    abstract fun bindHostLauncher(impl: TransferHostLauncherImpl): TransferHostLauncher
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WorkerEntryPoint {
    fun hostLauncher(): TransferHostLauncher
    fun downloadDao(): DownloadDao
    fun analyticsDao(): AnalyticsDao
    fun browserDao(): BrowserDao
    fun settingsDataStore(): SettingsDataStore
    fun commandExecutor(): NotificationCommandExecutor
    fun quietHoursCalculator(): QuietHoursCalculator
    fun schedulingGateway(): SchedulingGateway
    fun smartScheduleController(): SmartScheduleController
    fun stagingManager(): com.udm.storage.StagingManager
    fun publisher(): com.udm.storage.Publisher
}
class OrchestrationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val ep = EntryPointAccessors.fromApplication(applicationContext, WorkerEntryPoint::class.java)
        val now = System.currentTimeMillis()
        val hasManualOverride = ep.downloadDao().manualOverrideRunnableCount(now) > 0
        if (!hasManualOverride && !ep.smartScheduleController().isAllowedNow(now)) return Result.success()
        if (ep.downloadDao().runnableWorkCount(now) == 0) return Result.success()
        ep.hostLauncher().ensureHostRunning()
        return Result.success()
    }
}
class DeferredPromptWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val ep = EntryPointAccessors.fromApplication(applicationContext, WorkerEntryPoint::class.java)
        val now = System.currentTimeMillis()
        val deferred = ep.downloadDao().dueQueuedRows(now)
        if (deferred.isEmpty()) return Result.success()

        val appSettings = ep.settingsDataStore().settings.first()
        val delay = ep.quietHoursCalculator().millisUntilEnd(
            nowMs = now,
            enabled = appSettings.quietHoursEnabled,
            startHour = appSettings.quietHoursStartHour,
            endHour = appSettings.quietHoursEndHour
        )
        if (delay > 0L) {
            ep.schedulingGateway().enqueueModeBPrompt(delay)
            return Result.success()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return Result.success()
        }

        val notifier = TransferNotifier(applicationContext)
        notifier.ensureChannel()

        val tapIntent = Intent(applicationContext, StartTransfersActivity::class.java)
        val pendingTap = PendingIntent.getActivity(
            applicationContext,
            7001,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(applicationContext, TransferNotifier.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(applicationContext.getString(R.string.notif_deferred_title))
            .setContentText(
                applicationContext.resources.getQuantityString(
                    R.plurals.notif_deferred_body,
                    deferred.size,
                    deferred.size
                )
            )
            .setAutoCancel(true)
            .setContentIntent(pendingTap)
            .addAction(0, applicationContext.getString(R.string.notif_deferred_start), pendingTap)

        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(TransferNotifier.NOTIFICATION_ID + 1, builder.build())
        return Result.success()
    }
}
class DeferredQueueWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val ep = EntryPointAccessors.fromApplication(applicationContext, WorkerEntryPoint::class.java)
        val now = System.currentTimeMillis()
        val hasManualOverride = ep.downloadDao().manualOverrideRunnableCount(now) > 0
        if (!hasManualOverride && !ep.smartScheduleController().isAllowedNow(now)) return Result.success()
        ep.hostLauncher().ensureHostRunning()
        return Result.success()
    }
}
class MaintenanceWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val ep = EntryPointAccessors.fromApplication(applicationContext, WorkerEntryPoint::class.java)
        val now = System.currentTimeMillis()
        val dayMs = 24L * 60L * 60 * 1000L
        val thirtyDaysMs = 30L * dayMs

        ep.analyticsDao().rollupSecondSamplesToMinutes(now - dayMs)
        ep.analyticsDao().purgeAllSamplesBefore(now - thirtyDaysMs)

        val appSettings = ep.settingsDataStore().settings.first()
        appSettings.logRetentionPolicy.days?.let { days ->
            if (days == 0) ep.analyticsDao().clearAllEvents()
            else ep.analyticsDao().deleteEventsBefore(now - days * dayMs)
        }

        val historyCutoff = now - appSettings.browserHistoryRetentionDays * dayMs
        ep.browserDao().deleteHistoryBefore(historyCutoff)

        return Result.success()
    }

    companion object {
        fun enqueuePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<MaintenanceWorker>(6, TimeUnit.HOURS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "tylos_maintenance",
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val isBootOrReplace = action == Intent.ACTION_BOOT_COMPLETED ||
                action == Intent.ACTION_MY_PACKAGE_REPLACED
        val isTimeChange = action == Intent.ACTION_TIME_CHANGED ||
                action == Intent.ACTION_TIMEZONE_CHANGED

        if (isBootOrReplace || isTimeChange) {
            val pendingResult = goAsync()
            val appContext = context.applicationContext
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    val ep = EntryPointAccessors.fromApplication(appContext, WorkerEntryPoint::class.java)
                    ep.smartScheduleController().rescheduleAll()
                    if (isBootOrReplace) {
                        MaintenanceWorker.enqueuePeriodic(appContext)
                        ep.schedulingGateway().enqueueDeferredOrchestrationSuspend()
                    }
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.N)
@AndroidEntryPoint
class TransferQuickSettingsTileService : TileService() {
    @Inject lateinit var repository: DownloadRepository

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clickInProgress = AtomicBoolean(false)

    override fun onStartListening() {
        super.onStartListening()
        serviceScope.launch { refreshTile() }
    }

    override fun onClick() {
        super.onClick()
        if (!clickInProgress.compareAndSet(false, true)) return
        serviceScope.launch {
            try {
                runCatching {
                    if (repository.hasActiveTransfers()) {
                        repository.pauseAll()
                    } else {
                        val resumed = repository.resumeAllPaused(includeScheduled = false)
                        if (resumed == 0 && repository.hasPendingQueue()) {
                            repository.wakeQueue()
                        }
                    }
                }.onFailure {
                    RedactingLogger.w("QuickTile", "Tile action failed: ${it.javaClass.simpleName}")
                }
                refreshTile()
            } finally {
                clickInProgress.set(false)
            }
        }
    }

    private suspend fun refreshTile() {
        val active = runCatching { repository.hasActiveTransfers() }.onFailure {
            RedactingLogger.w("QuickTile", "Tile refresh failed: ${it.javaClass.simpleName}")
        }.getOrDefault(false)
        withContext(Dispatchers.Main) {
            qsTile?.let { tile ->
                tile.label = getString(R.string.quick_tile_downloads)
                tile.icon = Icon.createWithResource(
                    this@TransferQuickSettingsTileService,
                    R.drawable.ic_qs_downloads
                )
                tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                tile.updateTile()
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}

