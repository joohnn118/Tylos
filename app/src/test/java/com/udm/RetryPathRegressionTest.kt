package com.udm

import android.content.Context
import android.content.ContextWrapper
import com.udm.common.DownloadPriority
import com.udm.common.DownloadStatus
import com.udm.common.ErrorClass
import com.udm.common.ExecutionHost
import com.udm.common.FileCategory
import com.udm.common.FinalizationState
import com.udm.common.PauseReason
import com.udm.common.RequestedAction
import com.udm.common.ValidatorType
import com.udm.data.DownloadDao
import com.udm.data.DownloadEntity
import com.udm.data.DownloadRepository
import com.udm.data.HostLauncherRegistry
import com.udm.data.QueueWakeSignal
import com.udm.data.RequestContextDao
import com.udm.data.RequestContextEntity
import com.udm.data.SettingsDataStore
import com.udm.data.TransferHostLauncher
import com.udm.data.TransientSecretStore
import com.udm.download.ActiveTransferRegistry
import com.udm.download.MetadataProbeQueue
import com.udm.download.OriginScopedHeaderProvider
import com.udm.download.TransferHostLauncherImpl
import com.udm.download.TransientCredentialStore
import com.udm.network.CapabilityProber
import com.udm.network.ConnectivityObserver
import com.udm.network.NativeProxyController
import com.udm.storage.StagingManager
import com.udm.storage.StorageSpaceChecker
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Provider

class RetryPathRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestContext(private val rootDir: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = rootDir
    }

    private class RecordingHostLauncher : TransferHostLauncher {
        val wakeCount = AtomicInteger(0)
        override suspend fun ensureHostRunning() {
            wakeCount.incrementAndGet()
        }
    }

    private suspend fun QueueWakeSignal.measureAwaitMillis(timeoutMs: Long): Long {
        val startNs = System.nanoTime()
        awaitWakeOrTimeout(timeoutMs)
        return (System.nanoTime() - startNs) / 1_000_000L
    }

    private data class RepoFixture(
        val repository: DownloadRepository,
        val dao: FakeDownloadDao,
        val launcher: RecordingHostLauncher,
        val wakeSignal: QueueWakeSignal,
        val credentialStore: TransientCredentialStore,
        val headerProvider: OriginScopedHeaderProvider
    )

    private fun createFixture(initialRows: List<DownloadEntity> = emptyList()): RepoFixture {
        val testContext = TestContext(tempFolder.newFolder("repo_ctx_${System.nanoTime()}"))
        val downloadDao = FakeDownloadDao(initialRows)
        val segmentDao = FakeSegmentDao()
        val requestContextDao = FakeRequestContextDao()
        val secretStore = TransientSecretStore()
        val credentialStore = TransientCredentialStore(requestContextDao, secretStore)
        val headerProvider = OriginScopedHeaderProvider(credentialStore)
        val activeCalls = ActiveTransferRegistry()
        val wakeSignal = QueueWakeSignal()
        val recordingLauncher = RecordingHostLauncher()
        val hostLauncherRegistry = HostLauncherRegistry(
            implProvider = Provider<TransferHostLauncherImpl> {
                error("TransferHostLauncherImpl must not be instantiated in JVM unit test")
            },
            queueWakeSignal = wakeSignal
        ).apply {
            delegate = recordingLauncher
        }

        val spaceChecker = object : StorageSpaceChecker(testContext) {
            override fun stagingDirectory(): File = File(testContext.filesDir, "staging").apply { mkdirs() }
            override fun availableBytes(directory: File): Long = 10L * 1024L * 1024L * 1024L
        }
        val stagingManager = StagingManager(spaceChecker)
        val baseClient = OkHttpClient()
        val probeQueue = MetadataProbeQueue(
            downloadDao = downloadDao,
            prober = CapabilityProber(baseClient, activeCalls),
            headerProvider = headerProvider,
            nativeProxyController = NativeProxyController(secretStore),
            baseClient = baseClient,
            connectivity = ConnectivityObserver(testContext),
            settings = SettingsDataStore(testContext),
            dispatchers = testDispatchers()
        )

        val repo = DownloadRepository(
            dao = downloadDao,
            segmentDao = segmentDao,
            stagingManager = stagingManager,
            credentialStore = credentialStore,
            activeCalls = activeCalls,
            hostLauncher = hostLauncherRegistry,
            queueWakeSignal = wakeSignal,
            metadataProbeQueue = probeQueue
        )

        return RepoFixture(
            repository = repo,
            dao = downloadDao,
            launcher = recordingLauncher,
            wakeSignal = wakeSignal,
            credentialStore = credentialStore,
            headerProvider = headerProvider
        )
    }

    private fun sampleDownload(
        id: Long,
        status: DownloadStatus,
        pauseReason: PauseReason = PauseReason.NONE,
        retryCount: Int = 0,
        nextRetryAt: Long? = null,
        scheduledAt: Long? = null,
        errorCode: String? = null,
        errorClass: ErrorClass? = null,
        finishedAt: Long? = null,
        ownerToken: String? = null,
        ownerHeartbeatAt: Long? = null,
        executionHost: ExecutionHost = ExecutionHost.NONE,
        manualOverride: Boolean = false
    ): DownloadEntity = DownloadEntity(
        id = id,
        url = "https://cdn.example.com/files/archive_$id.zip",
        host = "cdn.example.com",
        path = "/files/archive_$id.zip",
        fileName = "archive_$id.zip",
        status = status,
        pauseReason = pauseReason,
        retryCount = retryCount,
        nextRetryAt = nextRetryAt,
        scheduledAt = scheduledAt,
        errorCode = errorCode,
        errorClass = errorClass,
        finishedAt = finishedAt,
        ownerToken = ownerToken,
        ownerHeartbeatAt = ownerHeartbeatAt,
        executionHost = executionHost,
        manualOverride = manualOverride,
        createdAt = 1_000L + id
    )

    // -------------------------------------------------------------------------
    // 1. DownloadRepository.retry: FAILED, PAUSED, and QUEUED (backoff/scheduled)
    // -------------------------------------------------------------------------

    @Test
    fun repositoryRetry_failedPausedAndWaitingQueued_resetsStateToQueuedAndWakesHost() = runBlocking {
        val now = 10_000L
        val failed = sampleDownload(
            id = 1L,
            status = DownloadStatus.FAILED,
            retryCount = 5,
            errorCode = "http_503",
            errorClass = ErrorClass.TRANSIENT,
            finishedAt = 9_000L,
            ownerToken = "stale-lease",
            ownerHeartbeatAt = 8_000L,
            executionHost = ExecutionHost.FOREGROUND_SERVICE
        )
        val paused = sampleDownload(
            id = 2L,
            status = DownloadStatus.PAUSED,
            pauseReason = PauseReason.QUOTA_EXCEEDED,
            retryCount = 2,
            errorCode = "quota",
            errorClass = ErrorClass.POLICY
        )
        val waitingBackoff = sampleDownload(
            id = 3L,
            status = DownloadStatus.QUEUED,
            retryCount = 3,
            nextRetryAt = now + 60_000L,
            scheduledAt = now + 120_000L,
            ownerToken = "held-but-backing-off"
        )

        val fixture = createFixture(listOf(failed, paused, waitingBackoff))

        fixture.repository.retry(1L, manualOverride = true)
        val updated1 = fixture.dao.getById(1L)!!
        assertEquals(DownloadStatus.QUEUED, updated1.status)
        assertEquals(PauseReason.NONE, updated1.pauseReason)
        assertEquals(RequestedAction.RETRY, updated1.requestedAction)
        assertEquals(0, updated1.retryCount)
        assertNull(updated1.errorCode)
        assertNull(updated1.errorClass)
        assertNull(updated1.finishedAt)
        assertNull(updated1.nextRetryAt)
        assertNull(updated1.scheduledAt)
        assertNull(updated1.ownerToken)
        assertNull(updated1.ownerHeartbeatAt)
        assertEquals(ExecutionHost.NONE, updated1.executionHost)
        assertTrue(updated1.manualOverride)
        assertEquals(1, fixture.launcher.wakeCount.get())
        assertTrue(
            "Expected immediate wake signal after retry",
            fixture.wakeSignal.measureAwaitMillis(500L) < 300L
        )

        fixture.repository.retry(2L, manualOverride = true)
        val updated2 = fixture.dao.getById(2L)!!
        assertEquals(DownloadStatus.QUEUED, updated2.status)
        assertEquals(PauseReason.NONE, updated2.pauseReason)
        assertEquals(0, updated2.retryCount)
        assertEquals(RequestedAction.RETRY, updated2.requestedAction)
        assertEquals(2, fixture.launcher.wakeCount.get())

        fixture.repository.retry(3L, manualOverride = true)
        val updated3 = fixture.dao.getById(3L)!!
        assertEquals(DownloadStatus.QUEUED, updated3.status)
        assertEquals(0, updated3.retryCount)
        assertNull(updated3.nextRetryAt)
        assertNull(updated3.scheduledAt)
        assertNull(updated3.ownerToken)
        assertTrue(updated3.manualOverride)
        assertEquals(3, fixture.launcher.wakeCount.get())

        // All three must now be dispatchable immediately.
        val dispatchable = fixture.dao.nextDispatchable(now = now, limit = 10)
        assertEquals(listOf(1L, 2L, 3L), dispatchable.map { it.id })
    }

    // -------------------------------------------------------------------------
    // 2. DownloadRepository.retry: Already-QUEUED fallback wakes host even when requestRetry returns 0
    // -------------------------------------------------------------------------

    @Test
    fun repositoryRetry_whenAlreadyQueuedAndRequestRetryUpdatesZeroRows_stillWakesHost() = runBlocking {
        // QUEUED with non-null ownerToken and null nextRetryAt/scheduledAt -> requestRetry WHERE returns 0 rows.
        val alreadyQueuedWithOwner = sampleDownload(
            id = 10L,
            status = DownloadStatus.QUEUED,
            ownerToken = "active-owner-token",
            ownerHeartbeatAt = 5_000L,
            executionHost = ExecutionHost.FOREGROUND_SERVICE
        )
        val fixture = createFixture(listOf(alreadyQueuedWithOwner))

        fixture.repository.retry(10L)

        assertEquals(1, fixture.dao.requestRetryCalls.get())
        assertEquals(0, fixture.dao.lastRequestRetryUpdated)
        assertEquals(
            "Host must still be woken when download is already QUEUED",
            1,
            fixture.launcher.wakeCount.get()
        )
        assertTrue(
            "Expected immediate wake signal for already-QUEUED fallback",
            fixture.wakeSignal.measureAwaitMillis(500L) < 300L
        )
    }

    // -------------------------------------------------------------------------
    // 3. DownloadRepository.retry: Non-retryable states must NOT wake host
    // -------------------------------------------------------------------------

    @Test
    fun repositoryRetry_activeCompletedCancelledOrMissing_doesNotWakeHost() = runBlocking {
        val rows = listOf(
            sampleDownload(id = 20L, status = DownloadStatus.ACTIVE, ownerToken = "tok"),
            sampleDownload(id = 21L, status = DownloadStatus.COMPLETED, finishedAt = 5_000L),
            sampleDownload(id = 22L, status = DownloadStatus.CANCELLED)
        )
        val fixture = createFixture(rows)

        fixture.repository.retry(20L)
        fixture.repository.retry(21L)
        fixture.repository.retry(22L)
        fixture.repository.retry(999L)

        assertEquals(0, fixture.launcher.wakeCount.get())
        assertTrue(
            "Expected awaitWakeOrTimeout to wait for full timeout when no wake occurred",
            fixture.wakeSignal.measureAwaitMillis(100L) >= 75L
        )
    }

    // -------------------------------------------------------------------------
    // 4. DownloadRepository.resume & resumeMany: resets retryCount & finishedAt
    // -------------------------------------------------------------------------

    @Test
    fun repositoryResumeAndResumeMany_resetRetryCountAndFinishedAtAndWakeHostOnlyWhenChanged() = runBlocking {
        val paused = sampleDownload(
            id = 30L,
            status = DownloadStatus.PAUSED,
            pauseReason = PauseReason.USER,
            retryCount = 4,
            finishedAt = 2_000L,
            errorCode = "old_err",
            errorClass = ErrorClass.TRANSIENT
        )
        val failed = sampleDownload(
            id = 31L,
            status = DownloadStatus.FAILED,
            retryCount = 5,
            finishedAt = 3_000L,
            errorCode = "http_500",
            errorClass = ErrorClass.TRANSIENT
        )
        val completed = sampleDownload(
            id = 32L,
            status = DownloadStatus.COMPLETED,
            finishedAt = 4_000L
        )
        val fixture = createFixture(listOf(paused, failed, completed))

        fixture.repository.resume(30L, manualOverride = true)
        val afterSingle = fixture.dao.getById(30L)!!
        assertEquals(DownloadStatus.QUEUED, afterSingle.status)
        assertEquals(0, afterSingle.retryCount)
        assertNull(afterSingle.finishedAt)
        assertNull(afterSingle.errorCode)
        assertEquals(RequestedAction.RESUME, afterSingle.requestedAction)
        assertEquals(1, fixture.launcher.wakeCount.get())

        val count = fixture.repository.resumeMany(listOf(31L, 32L), manualOverride = true)
        assertEquals(1, count)
        val afterBatch = fixture.dao.getById(31L)!!
        assertEquals(DownloadStatus.QUEUED, afterBatch.status)
        assertEquals(0, afterBatch.retryCount)
        assertNull(afterBatch.finishedAt)
        assertEquals(2, fixture.launcher.wakeCount.get())

        // Resuming only COMPLETED id updates 0 rows -> must NOT wake host.
        val noOpCount = fixture.repository.resumeMany(listOf(32L))
        assertEquals(0, noOpCount)
        assertEquals(2, fixture.launcher.wakeCount.get())
    }

    // -------------------------------------------------------------------------
    // 5. Refresh URL purges stale credentials & wakes host; OriginScopedHeaderProvider respects OriginScope
    // -------------------------------------------------------------------------

    @Test
    fun repositoryRefreshUrl_purgesCredentialsAndOriginScopedHeadersPreventCrossOriginLeak() = runBlocking {
        val expired = sampleDownload(id = 40L, status = DownloadStatus.FAILED, errorCode = "http_403", errorClass = ErrorClass.AUTH)
        val fixture = createFixture(listOf(expired))

        fixture.credentialStore.store(
            downloadId = 40L,
            url = "https://files.example.com/old.zip",
            userAgent = "TylosBrowser/2.1",
            referer = "https://files.example.com/page",
            cookieHeader = "session=secret"
        )

        // Same registrable domain receives Cookie & Referer; cross-origin receives only User-Agent.
        val sameDomainHeaders = fixture.headerProvider.headersFor(40L, "https://cdn.example.com/new.zip")
        assertEquals("TylosBrowser/2.1", sameDomainHeaders["User-Agent"])
        assertEquals("session=secret", sameDomainHeaders["Cookie"])
        assertEquals("https://files.example.com/page", sameDomainHeaders["Referer"])

        val crossOriginHeaders = fixture.headerProvider.headersFor(40L, "https://other-site.org/new.zip")
        assertEquals("TylosBrowser/2.1", crossOriginHeaders["User-Agent"])
        assertNull(crossOriginHeaders["Cookie"])
        assertNull(crossOriginHeaders["Referer"])

        // refreshUrl must purge old credentials and wake host.
        fixture.repository.refreshUrl(
            id = 40L,
            newUrl = "https://mirror.example.org/fresh.zip",
            newHost = "mirror.example.org",
            newPath = "/fresh.zip"
        )
        assertNull(fixture.credentialStore.load(40L))
        assertEquals(1, fixture.launcher.wakeCount.get())
        val refreshed = fixture.dao.getById(40L)!!
        assertEquals(DownloadStatus.QUEUED, refreshed.status)
        assertEquals("https://mirror.example.org/fresh.zip", refreshed.url)
        assertEquals(0, refreshed.retryCount)
    }

    // -------------------------------------------------------------------------
    // 6. Action wake flags & status terminal invariants
    // -------------------------------------------------------------------------

    @Test
    fun requestedActionAndStatusInvariants_matchRetryAndDispatchContract() {
        assertTrue(RequestedAction.RETRY.wakesHost)
        assertTrue(RequestedAction.RESUME.wakesHost)
        assertTrue(RequestedAction.START.wakesHost)
        assertTrue(RequestedAction.REVALIDATE.wakesHost)
        assertTrue(RequestedAction.RESTART.wakesHost)
        assertFalse(RequestedAction.NONE.wakesHost)
        assertFalse(RequestedAction.PAUSE.wakesHost)
        assertFalse(RequestedAction.CANCEL.wakesHost)

        assertTrue(DownloadStatus.COMPLETED.isTerminal)
        assertTrue(DownloadStatus.FAILED.isTerminal)
        assertTrue(DownloadStatus.CANCELLED.isTerminal)
        assertFalse(DownloadStatus.QUEUED.isTerminal)
        assertFalse(DownloadStatus.ACTIVE.isTerminal)
        assertFalse(DownloadStatus.PAUSED.isTerminal)
        assertFalse(DownloadStatus.VERIFYING.isTerminal)
        assertFalse(DownloadStatus.PUBLISHING.isTerminal)
    }

    // -------------------------------------------------------------------------
    // In-memory Fake DAOs (matching Daos.kt contracts for JVM unit testing)
    // -------------------------------------------------------------------------

    private class FakeRequestContextDao : RequestContextDao {
        private val map = ConcurrentHashMap<Long, RequestContextEntity>()
        override suspend fun get(downloadId: Long): RequestContextEntity? = map[downloadId]
        override suspend fun upsert(entity: RequestContextEntity): Long {
            map[entity.downloadId] = entity
            return entity.downloadId
        }
        override suspend fun purge(downloadId: Long): Int = if (map.remove(downloadId) != null) 1 else 0
        override suspend fun purgeOrphans(): Int = 0
        override suspend fun purgeAll() = map.clear()
    }

    private class FakeDownloadDao(initial: List<DownloadEntity> = emptyList()) : DownloadDao {
        private val lock = Any()
        private val idGen = AtomicLong(1L)
        private val rows = LinkedHashMap<Long, DownloadEntity>()
        private val state = MutableStateFlow<List<DownloadEntity>>(emptyList())

        val requestRetryCalls = AtomicInteger(0)
        @Volatile var lastRequestRetryUpdated: Int = -1

        init {
            initial.forEach { entity ->
                val id = if (entity.id > 0L) {
                    idGen.updateAndGet { cur -> maxOf(cur, entity.id + 1L) }
                    entity.id
                } else {
                    idGen.getAndIncrement()
                }
                rows[id] = entity.copy(id = id)
            }
            publishLocked()
        }

        private fun publishLocked() {
            state.value = rows.values.toList()
        }

        private fun isDispatchableRow(e: DownloadEntity, now: Long): Boolean {
            val scheduleReady = e.scheduledAt == null || e.scheduledAt <= now
            if (!scheduleReady) return false
            return when (e.status) {
                DownloadStatus.QUEUED -> e.nextRetryAt == null || e.nextRetryAt <= now
                DownloadStatus.PAUSED -> e.requestedAction in setOf(
                    RequestedAction.RESUME,
                    RequestedAction.START,
                    RequestedAction.RETRY,
                    RequestedAction.REVALIDATE,
                    RequestedAction.RESTART
                )
                DownloadStatus.FAILED -> e.requestedAction in setOf(
                    RequestedAction.RETRY,
                    RequestedAction.REVALIDATE,
                    RequestedAction.RESTART
                )
                DownloadStatus.CANCELLED, DownloadStatus.COMPLETED -> e.requestedAction == RequestedAction.RESTART
                else -> false
            }
        }

        override fun observeById(id: Long): Flow<DownloadEntity?> = state.map { list -> list.firstOrNull { it.id == id } }
        override suspend fun getById(id: Long): DownloadEntity? = synchronized(lock) { rows[id] }
        override fun observeAll(): Flow<List<DownloadEntity>> = state
        override fun observeByStatus(statuses: List<DownloadStatus>): Flow<List<DownloadEntity>> =
            state.map { list -> list.filter { it.status in statuses } }
        override fun observeCompletedByCategory(category: FileCategory): Flow<List<DownloadEntity>> =
            state.map { list -> list.filter { it.status == DownloadStatus.COMPLETED && it.category == category } }
        override fun observeActiveCount(): Flow<Int> = state.map { list -> list.count { it.status == DownloadStatus.ACTIVE } }
        override fun observeTotalCompletedBytes(): Flow<Long> = MutableStateFlow(0L)
        override fun observeTotalCompletedBytesSince(sinceMs: Long): Flow<Long> = MutableStateFlow(0L)
        override fun observeCompletedCount(): Flow<Int> = MutableStateFlow(0)
        override fun observeCompletedCountSince(sinceMs: Long): Flow<Int> = MutableStateFlow(0)
        override fun observeFailedCount(): Flow<Int> = MutableStateFlow(0)
        override fun observeFailedCountSince(sinceMs: Long): Flow<Int> = MutableStateFlow(0)
        override suspend fun findByNormalizedKey(key: String): DownloadEntity? = null
        override suspend fun findByNormalizedKeyExcluding(key: String, selfId: Long): DownloadEntity? = null
        override suspend fun findByHostAndPath(host: String, path: String): List<DownloadEntity> = emptyList()
        override suspend fun allIds(): List<Long> = synchronized(lock) { rows.keys.toList() }

        override suspend fun insert(entity: DownloadEntity): Long = synchronized(lock) {
            val id = if (entity.id > 0L) {
                idGen.updateAndGet { cur -> maxOf(cur, entity.id + 1L) }
                entity.id
            } else {
                idGen.getAndIncrement()
            }
            rows[id] = entity.copy(id = id)
            publishLocked()
            id
        }

        override suspend fun insertAll(entities: List<DownloadEntity>): List<Long> = entities.map { insert(it) }

        override suspend fun deleteById(id: Long) {
            synchronized(lock) {
                rows.remove(id)
                publishLocked()
            }
        }

        override suspend fun requestAction(id: Long, action: RequestedAction): Int = synchronized(lock) {
            val cur = rows[id] ?: return 0
            if (cur.status in setOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED, DownloadStatus.CANCELLED)) return 0
            rows[id] = cur.copy(requestedAction = action)
            publishLocked()
            1
        }

        override suspend fun pauseQueuedImmediately(id: Long): Int = synchronized(lock) {
            val cur = rows[id] ?: return 0
            if (cur.status != DownloadStatus.QUEUED) return 0
            rows[id] = cur.copy(
                status = DownloadStatus.PAUSED,
                pauseReason = PauseReason.USER,
                requestedAction = RequestedAction.NONE,
                manualOverride = false
            )
            publishLocked()
            1
        }

        override suspend fun requestPauseActive(id: Long): Int = synchronized(lock) {
            val cur = rows[id] ?: return 0
            if (cur.status !in setOf(DownloadStatus.ACTIVE, DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING)) return 0
            rows[id] = cur.copy(requestedAction = RequestedAction.PAUSE, pauseReason = PauseReason.USER, manualOverride = false)
            publishLocked()
            1
        }

        override suspend fun prepareForResume(id: Long, manualOverride: Boolean): Int = synchronized(lock) {
            val cur = rows[id] ?: return 0
            if (cur.status !in setOf(DownloadStatus.PAUSED, DownloadStatus.QUEUED, DownloadStatus.FAILED)) return 0
            rows[id] = cur.copy(
                status = DownloadStatus.QUEUED,
                pauseReason = PauseReason.NONE,
                nextRetryAt = null,
                scheduledAt = null,
                errorCode = null,
                errorClass = null,
                finishedAt = null,
                retryCount = 0,
                requestedAction = RequestedAction.RESUME,
                manualOverride = manualOverride,
                ownerToken = null,
                ownerHeartbeatAt = null,
                executionHost = ExecutionHost.NONE
            )
            publishLocked()
            1
        }

        override suspend fun cancelIdleImmediately(id: Long): Int = 0
        override suspend fun requestCancelActive(id: Long): Int = 0

        override suspend fun requestRetry(id: Long, manualOverride: Boolean): Int = synchronized(lock) {
            requestRetryCalls.incrementAndGet()
            val cur = rows[id]
            val eligible = cur != null && (
                    cur.status == DownloadStatus.FAILED ||
                            cur.status == DownloadStatus.PAUSED ||
                            (cur.status == DownloadStatus.QUEUED &&
                                    (cur.ownerToken == null || cur.nextRetryAt != null || cur.scheduledAt != null))
                    )
            if (!eligible) {
                lastRequestRetryUpdated = 0
                return 0
            }
            rows[id] = cur!!.copy(
                status = DownloadStatus.QUEUED,
                pauseReason = PauseReason.NONE,
                errorCode = null,
                errorClass = null,
                finishedAt = null,
                retryCount = 0,
                nextRetryAt = null,
                scheduledAt = null,
                requestedAction = RequestedAction.RETRY,
                manualOverride = manualOverride,
                ownerToken = null,
                ownerHeartbeatAt = null,
                executionHost = ExecutionHost.NONE
            )
            publishLocked()
            lastRequestRetryUpdated = 1
            1
        }

        override suspend fun requestRevalidate(id: Long, manualOverride: Boolean): Int = 0
        override suspend fun requestRestart(id: Long, manualOverride: Boolean): Int = 0
        override suspend fun clearManualOverride(id: Long): Int = 0
        override suspend fun maxQueueOrder(): Long = synchronized(lock) { rows.values.maxOfOrNull { it.queueOrder } ?: 0L }
        override suspend fun clearHandledAction(id: Long, handled: RequestedAction): Int = 0

        override suspend fun transitionToQueuedForCommand(id: Long): Int = synchronized(lock) {
            val cur = rows[id] ?: return 0
            rows[id] = cur.copy(
                status = DownloadStatus.QUEUED,
                pauseReason = PauseReason.NONE,
                errorCode = null,
                errorClass = null,
                finishedAt = null,
                retryCount = 0,
                nextRetryAt = null,
                scheduledAt = null,
                requestedAction = RequestedAction.NONE
            )
            publishLocked()
            1
        }

        override suspend fun updateUrlForRefresh(id: Long, url: String): Int = 0
        override suspend fun updateFileName(id: Long, fileName: String): Int = 0
        override suspend fun updateRemuxedOutput(
            id: Long,
            fileName: String,
            mimeType: String,
            category: FileCategory,
            totalBytes: Long
        ): Int = 0
        override suspend fun updatePriorityIfEditable(id: Long, priority: DownloadPriority): Int = 0
        override suspend fun updateQueueOrder(id: Long, queueOrder: Long): Int = 0
        override suspend fun updateConnectionsIfEditable(id: Long, count: Int): Int = 0
        override suspend fun updateSpeedLimitIfEditable(id: Long, bytesPerSecond: Long): Int = 0
        override suspend fun updateSourceUrlIfEditable(id: Long, url: String, host: String, path: String): Int = 0

        override suspend fun refreshExpiredUrl(
            id: Long,
            newUrl: String,
            newHost: String,
            newPath: String,
            originPageUrl: String?
        ): Int = synchronized(lock) {
            val cur = rows[id] ?: return 0
            rows[id] = cur.copy(
                url = newUrl,
                finalUrl = null,
                host = newHost,
                path = newPath,
                originPageUrl = originPageUrl ?: cur.originPageUrl,
                status = DownloadStatus.QUEUED,
                requestedAction = RequestedAction.START,
                pauseReason = PauseReason.NONE,
                manualOverride = true,
                retryCount = 0,
                errorCode = null,
                errorClass = null,
                nextRetryAt = null,
                scheduledAt = null,
                ownerToken = null,
                ownerHeartbeatAt = null,
                executionHost = ExecutionHost.NONE
            )
            publishLocked()
            1
        }

        override suspend fun claimLease(id: Long, token: String, host: ExecutionHost, now: Long, staleBefore: Long): Int = 0
        override suspend fun heartbeat(id: Long, token: String, now: Long): Int = 0
        override suspend fun releaseLease(id: Long, token: String): Int = 0
        override suspend fun findStaleActive(staleBefore: Long): List<DownloadEntity> = emptyList()
        override suspend fun findStaleVerifying(staleBefore: Long): List<DownloadEntity> = emptyList()
        override suspend fun findStalePublishing(staleBefore: Long): List<DownloadEntity> = emptyList()
        override suspend fun casToActive(
            id: Long,
            from: DownloadStatus,
            to: DownloadStatus,
            reason: PauseReason,
            startedAt: Long,
            token: String,
            host: ExecutionHost,
            now: Long
        ): Int = 0
        override suspend fun casStatus(id: Long, from: DownloadStatus, to: DownloadStatus, reason: PauseReason): Int = 0
        override suspend fun casStatusForLease(
            id: Long,
            from: DownloadStatus,
            to: DownloadStatus,
            reason: PauseReason,
            token: String
        ): Int = 0
        override suspend fun casActiveStage(
            id: Long,
            from: DownloadStatus,
            to: DownloadStatus,
            reason: PauseReason,
            token: String,
            now: Long
        ): Int = 0
        override suspend fun casStatusIfTokenMatches(
            id: Long,
            from: DownloadStatus,
            to: DownloadStatus,
            reason: PauseReason,
            expectedToken: String?
        ): Int = 0
        override suspend fun casToFailed(
            id: Long,
            to: DownloadStatus,
            code: String?,
            errorClass: ErrorClass?,
            finishedAt: Long?,
            retryCount: Int,
            nextRetryAt: Long?
        ): Int = 0
        override suspend fun casToFailedForLease(
            id: Long,
            token: String,
            to: DownloadStatus,
            code: String?,
            errorClass: ErrorClass?,
            finishedAt: Long?,
            retryCount: Int,
            nextRetryAt: Long?
        ): Int = 0
        override suspend fun casToCompleted(id: Long, finishedAt: Long, actualSha256: String?): Int = 0
        override suspend fun casToCompletedPublished(
            id: Long,
            finishedAt: Long,
            actualSha256: String?,
            publishTargetUri: String
        ): Int = 0
        override suspend fun casToCompletedPublishedForLease(
            id: Long,
            token: String,
            finishedAt: Long,
            actualSha256: String?,
            publishTargetUri: String
        ): Int = 0
        override suspend fun updateProgress(id: Long, bytes: Long, token: String): Int = 0
        override suspend fun addActiveDuration(id: Long, deltaMs: Long): Int = 0
        override suspend fun updateFinalization(
            id: Long,
            state: FinalizationState,
            targetUri: String?,
            tempName: String?
        ): Int = 0
        override suspend fun updateFinalizationForLease(
            id: Long,
            token: String,
            state: FinalizationState,
            targetUri: String?,
            tempName: String?
        ): Int = 0
        override suspend fun applyLightweightHeadProbe(id: Long, totalBytes: Long): Int = 0
        override suspend fun applyProbeResult(
            id: Long,
            totalBytes: Long?,
            mimeType: String?,
            fileName: String,
            finalUrl: String?,
            supportsRange: Boolean,
            validatorType: ValidatorType,
            eTag: String?,
            lastModified: String?,
            normalizedKey: String?,
            category: FileCategory
        ): Int = 0
        override suspend fun markUnsegmentable(id: Long): Int = 0
        override suspend fun resetForRestart(id: Long): Int = 0
        override suspend fun resetForRevalidate(id: Long): Int = 0

        override suspend fun nextDispatchable(now: Long, limit: Int): List<DownloadEntity> = synchronized(lock) {
            rows.values
                .filter { isDispatchableRow(it, now) }
                .sortedWith(
                    compareByDescending<DownloadEntity> { it.manualOverride }
                        .thenBy { it.queueOrder }
                        .thenBy { it.createdAt }
                )
                .take(limit)
        }

        override suspend fun nextManualOverrideDispatchable(now: Long, limit: Int): List<DownloadEntity> = synchronized(lock) {
            rows.values
                .filter { it.manualOverride && isDispatchableRow(it, now) }
                .sortedWith(compareBy<DownloadEntity> { it.queueOrder }.thenBy { it.createdAt })
                .take(limit)
        }

        override suspend fun manualOverrideRunnableCount(now: Long): Int = synchronized(lock) {
            rows.values.count { it.manualOverride && (it.status == DownloadStatus.ACTIVE || isDispatchableRow(it, now)) }
        }

        override suspend fun preemptionCandidate(belowOrEqual: DownloadPriority): DownloadEntity? = null

        override suspend fun runnableWorkCount(now: Long): Int = synchronized(lock) {
            rows.values.count {
                it.status in setOf(DownloadStatus.ACTIVE, DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING) ||
                        isDispatchableRow(it, now)
            }
        }

        override fun observeHostVisible(): Flow<List<DownloadEntity>> = MutableStateFlow(emptyList())
        override suspend fun dueQueuedRows(now: Long): List<DownloadEntity> = emptyList()
        override suspend fun commandableRows(): List<DownloadEntity> = emptyList()
        override suspend fun estimatedRemainingBytes(): Long = 0L
        override fun observeRecoveryItems(): Flow<List<DownloadEntity>> = MutableStateFlow(emptyList())
        override fun observeDistinctCategories(): Flow<List<FileCategory>> = MutableStateFlow(emptyList())
        override fun observeCompletedFiltered(category: String, sort: String): Flow<List<DownloadEntity>> = MutableStateFlow(emptyList())
        override suspend fun findCompletedInPrivateStorage(): List<DownloadEntity> = emptyList()
        override suspend fun markMigratedToTree(id: Long, treeUri: String, targetUri: String?): Int = 0
        override suspend fun pauseAllQueuedWithReason(reason: PauseReason): Int = 0
        override suspend fun pauseNonManualQueuedForSchedule(): Int = 0
        override suspend fun requestPauseAllActive(): Int = 0
        override suspend fun activeTransferIds(): List<Long> = emptyList()
        override suspend fun activeNonManualTransferIds(): List<Long> = emptyList()
        override suspend fun resumePausedByReason(reason: PauseReason): Int = 0
        override suspend fun pausedRowsByReason(reason: PauseReason): List<DownloadEntity> = emptyList()
        override suspend fun resumePausedByIds(ids: List<Long>, reason: PauseReason): Int = 0
        override suspend fun pauseQueuedByIds(ids: List<Long>, reason: PauseReason): Int = 0
        override suspend fun requestPauseActiveByIds(ids: List<Long>): Int = 0

        override suspend fun prepareForResumeByIds(ids: List<Long>, manualOverride: Boolean): Int = synchronized(lock) {
            var updated = 0
            for (id in ids) {
                val cur = rows[id] ?: continue
                if (cur.status !in setOf(DownloadStatus.PAUSED, DownloadStatus.QUEUED, DownloadStatus.FAILED)) continue
                rows[id] = cur.copy(
                    status = DownloadStatus.QUEUED,
                    pauseReason = PauseReason.NONE,
                    nextRetryAt = null,
                    scheduledAt = null,
                    errorCode = null,
                    errorClass = null,
                    finishedAt = null,
                    retryCount = 0,
                    requestedAction = RequestedAction.RESUME,
                    manualOverride = manualOverride,
                    ownerToken = null,
                    ownerHeartbeatAt = null,
                    executionHost = ExecutionHost.NONE
                )
                updated++
            }
            if (updated > 0) publishLocked()
            updated
        }

        override suspend fun resumeAllPaused(manualOverride: Boolean): Int = 0
        override suspend fun resumeAllUserPaused(manualOverride: Boolean): Int = 0
        override suspend fun scheduleIdleByIds(ids: List<Long>): Int = 0
        override suspend fun requestScheduleActiveByIds(ids: List<Long>): Int = 0
        override suspend fun unscheduleByIds(ids: List<Long>): Int = 0
        override suspend fun convertSchedulePausedToUser(): Int = 0
        override suspend fun pendingStopCommandIds(): List<Long> = emptyList()
        override suspend fun pendingQueueCount(): Int = 0
    }
}