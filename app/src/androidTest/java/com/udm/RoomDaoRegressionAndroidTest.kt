package com.udm

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.udm.common.DownloadStatus
import com.udm.common.ErrorClass
import com.udm.common.ExecutionHost
import com.udm.common.FinalizationState
import com.udm.common.PauseReason
import com.udm.common.RequestedAction
import com.udm.common.SegmentStatus
import com.udm.data.CheckpointDao
import com.udm.data.DownloadDao
import com.udm.data.DownloadEntity
import com.udm.data.DownloadSegmentEntity
import com.udm.data.SegmentDao
import com.udm.data.UdmDatabase
import com.udm.download.SegmentPlanner
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomDaoRegressionAndroidTest {

    private lateinit var db: UdmDatabase
    private lateinit var downloadDao: DownloadDao
    private lateinit var segmentDao: SegmentDao
    private lateinit var checkpointDao: CheckpointDao

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, UdmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        downloadDao = db.downloadDao()
        segmentDao = db.segmentDao()
        checkpointDao = db.checkpointDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun entity(
        name: String,
        status: DownloadStatus,
        requestedAction: RequestedAction = RequestedAction.NONE,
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
        manualOverride: Boolean = false,
        createdAt: Long = 1_000L
    ): DownloadEntity = DownloadEntity(
        url = "https://cdn.example.com/files/$name",
        host = "cdn.example.com",
        path = "/files/$name",
        fileName = name,
        status = status,
        requestedAction = requestedAction,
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
        createdAt = createdAt
    )

    // -------------------------------------------------------------------------
    // 1. Phase 1 SQL: requestRetry across FAILED, PAUSED, QUEUED variants, and non-retryable states
    // -------------------------------------------------------------------------

    @Test
    fun requestRetry_updatesEligibleRowsAndPreservesLiveQueuedOrTerminalRows() = runBlocking {
        val now = 50_000L

        val failedId = downloadDao.insert(
            entity(
                name = "failed.bin",
                status = DownloadStatus.FAILED,
                retryCount = 5,
                errorCode = "http_503",
                errorClass = ErrorClass.TRANSIENT,
                finishedAt = 40_000L,
                ownerToken = "stale-lease",
                ownerHeartbeatAt = 39_000L,
                executionHost = ExecutionHost.FOREGROUND_SERVICE
            )
        )
        val pausedId = downloadDao.insert(
            entity(
                name = "paused.bin",
                status = DownloadStatus.PAUSED,
                pauseReason = PauseReason.QUOTA_EXCEEDED,
                retryCount = 3,
                errorCode = "quota",
                errorClass = ErrorClass.POLICY
            )
        )
        val queuedBackoffId = downloadDao.insert(
            entity(
                name = "backoff.bin",
                status = DownloadStatus.QUEUED,
                retryCount = 4,
                nextRetryAt = now + 60_000L,
                ownerToken = "owner-backoff",
                ownerHeartbeatAt = now
            )
        )
        val queuedScheduledId = downloadDao.insert(
            entity(
                name = "scheduled.bin",
                status = DownloadStatus.QUEUED,
                retryCount = 2,
                scheduledAt = now + 120_000L,
                ownerToken = "owner-sched",
                ownerHeartbeatAt = now
            )
        )
        val queuedLiveOwnedId = downloadDao.insert(
            entity(
                name = "live_queued.bin",
                status = DownloadStatus.QUEUED,
                ownerToken = "live-token",
                ownerHeartbeatAt = now,
                executionHost = ExecutionHost.FOREGROUND_SERVICE
            )
        )
        val activeId = downloadDao.insert(
            entity(
                name = "active.bin",
                status = DownloadStatus.ACTIVE,
                ownerToken = "active-token",
                ownerHeartbeatAt = now
            )
        )
        val completedId = downloadDao.insert(
            entity(
                name = "done.bin",
                status = DownloadStatus.COMPLETED,
                finishedAt = now
            )
        )

        assertEquals(1, downloadDao.requestRetry(failedId, manualOverride = true))
        val failedAfter = downloadDao.getById(failedId)!!
        assertEquals(DownloadStatus.QUEUED, failedAfter.status)
        assertEquals(PauseReason.NONE, failedAfter.pauseReason)
        assertEquals(RequestedAction.RETRY, failedAfter.requestedAction)
        assertEquals(0, failedAfter.retryCount)
        assertNull(failedAfter.errorCode)
        assertNull(failedAfter.errorClass)
        assertNull(failedAfter.finishedAt)
        assertNull(failedAfter.nextRetryAt)
        assertNull(failedAfter.scheduledAt)
        assertNull(failedAfter.ownerToken)
        assertNull(failedAfter.ownerHeartbeatAt)
        assertEquals(ExecutionHost.NONE, failedAfter.executionHost)
        assertTrue(failedAfter.manualOverride)

        assertEquals(1, downloadDao.requestRetry(pausedId, manualOverride = true))
        val pausedAfter = downloadDao.getById(pausedId)!!
        assertEquals(DownloadStatus.QUEUED, pausedAfter.status)
        assertEquals(PauseReason.NONE, pausedAfter.pauseReason)
        assertEquals(0, pausedAfter.retryCount)
        assertEquals(RequestedAction.RETRY, pausedAfter.requestedAction)

        assertEquals(1, downloadDao.requestRetry(queuedBackoffId, manualOverride = true))
        val backoffAfter = downloadDao.getById(queuedBackoffId)!!
        assertEquals(0, backoffAfter.retryCount)
        assertNull(backoffAfter.nextRetryAt)
        assertNull(backoffAfter.ownerToken)

        assertEquals(1, downloadDao.requestRetry(queuedScheduledId, manualOverride = true))
        val schedAfter = downloadDao.getById(queuedScheduledId)!!
        assertEquals(0, schedAfter.retryCount)
        assertNull(schedAfter.scheduledAt)
        assertNull(schedAfter.ownerToken)

        // Live QUEUED row with ownerToken and no backoff/schedule must NOT be overwritten by requestRetry.
        assertEquals(0, downloadDao.requestRetry(queuedLiveOwnedId, manualOverride = true))
        assertEquals("live-token", downloadDao.getById(queuedLiveOwnedId)!!.ownerToken)

        // ACTIVE and COMPLETED rows must NOT be modified.
        assertEquals(0, downloadDao.requestRetry(activeId, manualOverride = true))
        assertEquals(0, downloadDao.requestRetry(completedId, manualOverride = true))
    }

    // -------------------------------------------------------------------------
    // 2. Phase 1 SQL: transitionToQueuedForCommand, prepareForResume, prepareForResumeByIds
    // -------------------------------------------------------------------------

    @Test
    fun resumeAndCommandTransitions_resetRetryCountAndFinishedAt() = runBlocking {
        val id1 = downloadDao.insert(
            entity(
                name = "cmd.bin",
                status = DownloadStatus.FAILED,
                retryCount = 6,
                errorCode = "http_500",
                errorClass = ErrorClass.TRANSIENT,
                finishedAt = 9_000L,
                nextRetryAt = 15_000L,
                scheduledAt = 20_000L,
                requestedAction = RequestedAction.RETRY
            )
        )
        assertEquals(1, downloadDao.transitionToQueuedForCommand(id1))
        val afterCmd = downloadDao.getById(id1)!!
        assertEquals(DownloadStatus.QUEUED, afterCmd.status)
        assertEquals(0, afterCmd.retryCount)
        assertNull(afterCmd.finishedAt)
        assertNull(afterCmd.errorCode)
        assertNull(afterCmd.errorClass)
        assertNull(afterCmd.nextRetryAt)
        assertNull(afterCmd.scheduledAt)
        assertEquals(RequestedAction.NONE, afterCmd.requestedAction)

        val id2 = downloadDao.insert(
            entity(
                name = "resume_single.bin",
                status = DownloadStatus.PAUSED,
                pauseReason = PauseReason.USER,
                retryCount = 4,
                finishedAt = 8_000L
            )
        )
        assertEquals(1, downloadDao.prepareForResume(id2, manualOverride = true))
        val afterSingle = downloadDao.getById(id2)!!
        assertEquals(DownloadStatus.QUEUED, afterSingle.status)
        assertEquals(0, afterSingle.retryCount)
        assertNull(afterSingle.finishedAt)
        assertEquals(RequestedAction.RESUME, afterSingle.requestedAction)

        val id3 = downloadDao.insert(
            entity(
                name = "resume_batch_failed.bin",
                status = DownloadStatus.FAILED,
                retryCount = 5,
                finishedAt = 7_000L
            )
        )
        val id4 = downloadDao.insert(
            entity(
                name = "resume_batch_done.bin",
                status = DownloadStatus.COMPLETED,
                finishedAt = 6_000L
            )
        )
        assertEquals(1, downloadDao.prepareForResumeByIds(listOf(id3, id4), manualOverride = true))
        val afterBatch = downloadDao.getById(id3)!!
        assertEquals(DownloadStatus.QUEUED, afterBatch.status)
        assertEquals(0, afterBatch.retryCount)
        assertNull(afterBatch.finishedAt)
        assertEquals(DownloadStatus.COMPLETED, downloadDao.getById(id4)!!.status)
    }

    // -------------------------------------------------------------------------
    // 3. Phase 1 SQL: All 4 dispatch queries include PAUSED with requestedAction = 'RETRY'
    // -------------------------------------------------------------------------

    @Test
    fun fourDispatchQueries_includePausedWithRetryActionAndRespectSchedule() = runBlocking {
        val now = 100_000L

        val pausedRetryManualId = downloadDao.insert(
            entity(
                name = "paused_retry_manual.bin",
                status = DownloadStatus.PAUSED,
                requestedAction = RequestedAction.RETRY,
                manualOverride = true,
                createdAt = 1_000L
            )
        )
        val pausedRetryFutureId = downloadDao.insert(
            entity(
                name = "paused_retry_future.bin",
                status = DownloadStatus.PAUSED,
                requestedAction = RequestedAction.RETRY,
                scheduledAt = now + 60_000L,
                manualOverride = true,
                createdAt = 1_001L
            )
        )
        val pausedIdleId = downloadDao.insert(
            entity(
                name = "paused_idle.bin",
                status = DownloadStatus.PAUSED,
                requestedAction = RequestedAction.NONE,
                manualOverride = true,
                createdAt = 1_002L
            )
        )

        val dispatchable = downloadDao.nextDispatchable(now = now, limit = 10)
        assertEquals(listOf(pausedRetryManualId), dispatchable.map { it.id })

        val manualDispatchable = downloadDao.nextManualOverrideDispatchable(now = now, limit = 10)
        assertEquals(listOf(pausedRetryManualId), manualDispatchable.map { it.id })

        assertEquals(1, downloadDao.manualOverrideRunnableCount(now = now))
        assertEquals(1, downloadDao.runnableWorkCount(now = now))

        // Once clock passes scheduledAt, pausedRetryFutureId also becomes dispatchable (pausedIdleId stays excluded).
        val later = now + 60_000L
        assertEquals(
            listOf(pausedRetryManualId, pausedRetryFutureId),
            downloadDao.nextDispatchable(now = later, limit = 10).map { it.id }
        )
        assertEquals(2, downloadDao.manualOverrideRunnableCount(now = later))
        assertEquals(2, downloadDao.runnableWorkCount(now = later))
        assertFalse(downloadDao.nextDispatchable(now = later, limit = 10).any { it.id == pausedIdleId })
    }

    // -------------------------------------------------------------------------
    // 4. Core Lease Isolation: *ForLease queries & CheckpointDao ownerToken guard
    // -------------------------------------------------------------------------

    @Test
    fun leaseScopedQueriesAndCheckpointDao_rejectStaleTokenAndHonorCancelGuard() = runBlocking {
        val now = 200_000L
        val id = downloadDao.insert(
            entity(
                name = "leased.bin",
                status = DownloadStatus.ACTIVE,
                ownerToken = "lease-A",
                ownerHeartbeatAt = now,
                executionHost = ExecutionHost.FOREGROUND_SERVICE
            )
        )

        // Stale token "lease-OLD" must fail every *ForLease update and CheckpointDao progress update.
        assertEquals(
            0,
            downloadDao.updateFinalizationForLease(
                id = id,
                token = "lease-OLD",
                state = FinalizationState.PUBLISHING,
                targetUri = "content://stale",
                tempName = "tmp"
            )
        )
        assertEquals(
            0,
            downloadDao.casToFailedForLease(
                id = id,
                token = "lease-OLD",
                to = DownloadStatus.FAILED,
                code = "stale_err",
                errorClass = ErrorClass.TRANSIENT,
                finishedAt = now,
                retryCount = 1,
                nextRetryAt = null
            )
        )
        assertEquals(
            0,
            downloadDao.casStatusForLease(
                id = id,
                from = DownloadStatus.ACTIVE,
                to = DownloadStatus.PAUSED,
                reason = PauseReason.USER,
                token = "lease-OLD"
            )
        )
        checkpointDao.checkpoint(
            downloads = listOf(CheckpointDao.DownloadProgress(id, 999_999L, "lease-OLD")),
            segments = emptyList()
        )
        val afterStale = downloadDao.getById(id)!!
        assertEquals(DownloadStatus.ACTIVE, afterStale.status)
        assertEquals(0L, afterStale.downloadedBytes)
        assertEquals(FinalizationState.NONE, afterStale.finalizationState)

        // Matching token "lease-A" succeeds for CheckpointDao & updateFinalizationForLease.
        checkpointDao.checkpoint(
            downloads = listOf(CheckpointDao.DownloadProgress(id, 4096L, "lease-A")),
            segments = emptyList()
        )
        assertEquals(4096L, downloadDao.getById(id)!!.downloadedBytes)

        assertEquals(
            1,
            downloadDao.updateFinalizationForLease(
                id = id,
                token = "lease-A",
                state = FinalizationState.PUBLISHING,
                targetUri = "content://target/1",
                tempName = ".udm_tmp"
            )
        )
        assertEquals(FinalizationState.PUBLISHING, downloadDao.getById(id)!!.finalizationState)

        // If user requested CANCEL while active, casToCompletedPublishedForLease must refuse completion.
        assertEquals(1, downloadDao.requestCancelActive(id))
        assertEquals(
            0,
            downloadDao.casToCompletedPublishedForLease(
                id = id,
                token = "lease-A",
                finishedAt = now + 500L,
                actualSha256 = "abc",
                publishTargetUri = "content://target/1"
            )
        )

        // Clearing CANCEL and completing with matching lease succeeds and releases lease.
        val idComplete = downloadDao.insert(
            entity(
                name = "completable.bin",
                status = DownloadStatus.PUBLISHING,
                ownerToken = "lease-B",
                ownerHeartbeatAt = now,
                executionHost = ExecutionHost.FOREGROUND_SERVICE
            )
        )
        assertEquals(
            1,
            downloadDao.casToCompletedPublishedForLease(
                id = idComplete,
                token = "lease-B",
                finishedAt = now + 1_000L,
                actualSha256 = "deadbeef",
                publishTargetUri = "content://final/2"
            )
        )
        val completed = downloadDao.getById(idComplete)!!
        assertEquals(DownloadStatus.COMPLETED, completed.status)
        assertEquals(FinalizationState.PUBLISHED, completed.finalizationState)
        assertEquals("content://final/2", completed.publishTargetUri)
        assertNull(completed.ownerToken)
        assertEquals(ExecutionHost.NONE, completed.executionHost)
    }

    // -------------------------------------------------------------------------
    // 5. SegmentDao: splitSegmentAtomic transaction & monotonic progress
    // -------------------------------------------------------------------------

    @Test
    fun segmentDao_splitSegmentAtomic_maintainsContiguousCoverAndRejectsStaleOrUnsafeSplit() = runBlocking {
        val downloadId = downloadDao.insert(
            entity(name = "big.bin", status = DownloadStatus.ACTIVE)
        )
        val totalBytes = 10_000_000L
        val donorRowId = segmentDao.insert(
            DownloadSegmentEntity(
                downloadId = downloadId,
                index = 0,
                startByte = 0L,
                endByte = totalBytes - 1L,
                currentByte = 1_000_000L,
                status = SegmentStatus.ACTIVE
            )
        )

        // Monotonic progress guard: smaller offset must NOT regress currentByte.
        segmentDao.updateProgress(donorRowId, 500_000L)
        assertEquals(1_000_000L, segmentDao.getForDownload(downloadId).single().currentByte)

        // Unsafe split where currentByte > newDonorEnd must return null without creating a new segment.
        assertNull(
            segmentDao.splitSegmentAtomic(
                downloadId = downloadId,
                donorRowId = donorRowId,
                donorIndex = 0,
                newDonorEnd = 900_000L,
                expectedDonorEnd = totalBytes - 1L,
                newStartByte = 900_001L,
                newEndByte = totalBytes - 1L
            )
        )
        assertEquals(1, segmentDao.count(downloadId))

        // Valid atomic split at 5_000_000L.
        val split = segmentDao.splitSegmentAtomic(
            downloadId = downloadId,
            donorRowId = donorRowId,
            donorIndex = 0,
            newDonorEnd = 4_999_999L,
            expectedDonorEnd = totalBytes - 1L,
            newStartByte = 5_000_000L,
            newEndByte = totalBytes - 1L
        )
        assertNotNull(split)
        assertEquals(1, split!!.index)

        val segments = segmentDao.getForDownload(downloadId)
        assertEquals(2, segments.size)
        assertEquals(0L, segments[0].startByte)
        assertEquals(4_999_999L, segments[0].endByte)
        assertEquals(5_000_000L, segments[1].startByte)
        assertEquals(totalBytes - 1L, segments[1].endByte)
        assertEquals(5_000_000L, segments[1].currentByte)
        assertTrue(SegmentPlanner.isContiguousCover(segments, totalBytes))

        // Stale expectedDonorEnd must return null without adding a 3rd segment.
        assertNull(
            segmentDao.splitSegmentAtomic(
                downloadId = downloadId,
                donorRowId = donorRowId,
                donorIndex = 0,
                newDonorEnd = 2_999_999L,
                expectedDonorEnd = totalBytes - 1L,
                newStartByte = 3_000_000L,
                newEndByte = totalBytes - 1L
            )
        )
        assertEquals(2, segmentDao.count(downloadId))
    }
}