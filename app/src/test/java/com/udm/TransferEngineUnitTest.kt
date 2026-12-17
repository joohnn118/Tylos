package com.udm

import com.udm.common.ErrorClass
import com.udm.common.SegmentStatus
import com.udm.data.DownloadSegmentEntity
import com.udm.download.ConnectionBudget
import com.udm.download.RetryPolicy
import com.udm.download.SegmentPlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class TransferEngineUnitTest {

    @Test
    fun connectionBudget_defaultLimitsMatchUnified48Budget() {
        val budget = ConnectionBudget()
        assertEquals(48, budget.totalConnections)
        assertEquals(8, budget.reservedBaseSlots)
        assertEquals(16, budget.maxPerDownload)
        assertEquals(0, budget.inUse)
        assertEquals(48, budget.snapshot)
    }

    @Test
    fun connectionBudget_antiDeadlockReservesBaseSlotsForConcurrentDownloads() = runBlocking {
        val budget = ConnectionBudget(
            totalConnections = 48,
            reservedBaseSlots = 8,
            maxPerDownload = 16
        )

        // First two 16-connection downloads get full 16 each (32 used).
        assertEquals(16, budget.acquireInitial(transferId = 1L, desired = 16))
        assertEquals(16, budget.acquireInitial(transferId = 2L, desired = 16))

        // Third download must leave 5 reserved base slots for downloads 4..8: 48 - 32 - 5 = 11.
        assertEquals(11, budget.acquireInitial(transferId = 3L, desired = 16))
        assertEquals(43, budget.inUse)

        // Extra ramp-up must not eat into reserved base slots.
        assertFalse(budget.tryAcquireExtra(transferId = 3L, maxForTransfer = 16))

        // Downloads 4..8 each immediately receive their guaranteed 1 base slot without deadlocking.
        for (id in 4L..8L) {
            assertEquals(1, budget.acquireInitial(transferId = id, desired = 16))
            assertEquals(1, budget.heldFor(id))
        }
        assertEquals(48, budget.inUse)
        assertEquals(0, budget.snapshot)
    }

    @Test
    fun connectionBudget_waitingTransferUnblocksWhenSlotReleased() = runBlocking {
        val budget = ConnectionBudget(
            totalConnections = 48,
            reservedBaseSlots = 8,
            maxPerDownload = 16
        )
        budget.acquireInitial(1L, 16)
        budget.acquireInitial(2L, 16)
        budget.acquireInitial(3L, 16)
        for (id in 4L..8L) {
            budget.acquireBase(id)
        }
        assertEquals(48, budget.inUse)

        val ninth = async(Dispatchers.Default) {
            budget.acquireBase(9L)
        }

        // Releasing one transfer unblocks the 9th transfer cleanly.
        budget.releaseAll(4L)
        val granted = withTimeout(2_000L) { ninth.await() }
        assertEquals(1, granted)
        assertEquals(0, budget.heldFor(4L))
        assertEquals(1, budget.heldFor(9L))
        assertEquals(48, budget.inUse)
    }

    @Test
    fun connectionBudget_overReleaseAndIdempotentReleaseAllAreSafe() = runBlocking {
        val budget = ConnectionBudget(48, 8, 16)
        assertEquals(4, budget.acquireInitial(10L, 4))
        assertEquals(2, budget.acquireInitial(20L, 2))
        assertEquals(6, budget.inUse)

        budget.release(10L, 2)
        assertEquals(2, budget.heldFor(10L))
        assertEquals(4, budget.inUse)

        // Over-releasing transfer 10 must never subtract transfer 20's slots.
        budget.release(10L, 99)
        assertEquals(0, budget.heldFor(10L))
        assertEquals(2, budget.heldFor(20L))
        assertEquals(2, budget.inUse)

        budget.release(999L, 5)
        assertEquals(2, budget.inUse)

        budget.releaseAll(20L)
        budget.releaseAll(20L)
        assertEquals(0, budget.inUse)
        assertEquals(48, budget.snapshot)
    }

    @Test
    fun connectionBudget_concurrentStressNeverExceedsCapOrLeaks() = runBlocking {
        val budget = ConnectionBudget(48, 8, 16)
        val peakInUse = AtomicInteger(0)

        val jobs = (1L..20L).map { id ->
            async(Dispatchers.Default) {
                repeat(25) {
                    val granted = budget.acquireInitial(id, desired = 8, maxForTransfer = 12)
                    assertTrue(granted >= 1)
                    peakInUse.updateAndGet { maxOf(it, budget.inUse) }
                    budget.tryAcquireExtra(id, maxForTransfer = 12)
                    peakInUse.updateAndGet { maxOf(it, budget.inUse) }
                    yield()
                    budget.releaseAll(id)
                }
            }
        }
        withTimeout(10_000L) { jobs.awaitAll() }

        assertTrue("Peak inUse ${peakInUse.get()} exceeded 48", peakInUse.get() <= 48)
        assertEquals(0, budget.inUse)
        assertEquals(48, budget.snapshot)
    }

    @Test
    fun segmentPlanner_plansContiguousCoverAndRespectsThresholds() {
        assertEquals(1, SegmentPlanner.desiredConnections(1L * 1024 * 1024, 8))
        assertEquals(4, SegmentPlanner.desiredConnections(2L * 1024 * 1024, 16))
        assertEquals(16, SegmentPlanner.desiredConnections(100L * 1024 * 1024, 32))

        assertEquals(1, SegmentPlanner.autoInitialConnections(1L * 1024 * 1024, 16))
        assertEquals(2, SegmentPlanner.autoInitialConnections(10L * 1024 * 1024, 16))
        assertEquals(4, SegmentPlanner.autoInitialConnections(64L * 1024 * 1024, 16))
        assertEquals(6, SegmentPlanner.autoInitialConnections(256L * 1024 * 1024, 16))
        assertEquals(8, SegmentPlanner.autoInitialConnections(1024L * 1024 * 1024, 16))
        assertEquals(3, SegmentPlanner.autoInitialConnections(1024L * 1024 * 1024, hostCap = 3))

        val total = 17_345_678L
        val ranges = SegmentPlanner.plan(total, 6)
        val entities = SegmentPlanner.toEntities(downloadId = 1L, ranges = ranges)
        assertTrue(SegmentPlanner.isContiguousCover(entities, total))
        assertEquals(total, ranges.sumOf { it.length })
    }

    @Test
    fun segmentPlanner_splitPointAndContiguousValidation() {
        val twoMb = 2L * 1024 * 1024
        val split = SegmentPlanner.splitPoint(0L, twoMb - 1)
        assertNotNull(split)
        assertEquals(0L, split!! % SegmentPlanner.ALIGNMENT)
        assertTrue(split >= SegmentPlanner.MIN_SPLIT_CHUNK_BYTES)
        assertTrue((twoMb - split) >= SegmentPlanner.MIN_SPLIT_CHUNK_BYTES)

        val tooSmall = SegmentPlanner.MIN_SPLIT_CHUNK_BYTES * 2 - 1
        assertNull(SegmentPlanner.splitPoint(0L, tooSmall - 1))

        val gapped = listOf(
            DownloadSegmentEntity(1, 1, 0, 0, 99, 0, SegmentStatus.PENDING),
            DownloadSegmentEntity(2, 1, 1, 101, 199, 101, SegmentStatus.PENDING)
        )
        assertFalse(SegmentPlanner.isContiguousCover(gapped, 200L))
        assertFalse(SegmentPlanner.isContiguousCover(emptyList(), 200L))
    }

    @Test
    fun retryPolicy_respectsLimitsErrorClassesAndMaxBackoff() {
        val disabled = RetryPolicy(maxAttempts = 0, baseSeconds = 10)
        assertFalse(disabled.isRetryable(ErrorClass.TRANSIENT, 0))

        val unlimited = RetryPolicy(maxAttempts = -1, baseSeconds = 15)
        assertTrue(unlimited.isRetryable(ErrorClass.TRANSIENT, 50))
        assertFalse(unlimited.isRetryable(ErrorClass.PERMANENT, 0))
        assertFalse(unlimited.isRetryable(ErrorClass.AUTH, 0))
        assertFalse(unlimited.isRetryable(ErrorClass.POLICY, 0))
        assertFalse(unlimited.isRetryable(ErrorClass.STORAGE, 0))

        val capped = RetryPolicy(maxAttempts = 3, baseSeconds = 15)
        assertTrue(capped.isRetryable(ErrorClass.TRANSIENT, 2))
        assertFalse(capped.isRetryable(ErrorClass.TRANSIENT, 3))

        assertEquals(15_000L, capped.nextDelayMillis(0))
        assertEquals(30_000L, capped.nextDelayMillis(1))
        assertEquals(60_000L, capped.nextDelayMillis(2))
        assertEquals(30L * 60L * 1000L, capped.nextDelayMillis(20))
    }
}
