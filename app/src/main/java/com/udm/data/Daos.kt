package com.udm.data

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.udm.common.*
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {

    @Query("SELECT * FROM download WHERE id = :id")
    fun observeById(id: Long): Flow<DownloadEntity?>

    @Query("SELECT * FROM download WHERE id = :id")
    suspend fun getById(id: Long): DownloadEntity?

    @Query("SELECT * FROM download ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("""
        SELECT * FROM download
         WHERE status IN (:statuses)
         ORDER BY queueOrder ASC, createdAt ASC
    """)
    fun observeByStatus(statuses: List<DownloadStatus>): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM download WHERE status = 'COMPLETED' AND category = :category ORDER BY finishedAt DESC")
    fun observeCompletedByCategory(category: FileCategory): Flow<List<DownloadEntity>>

    @Query("SELECT COUNT(*) FROM download WHERE status = 'ACTIVE'")
    fun observeActiveCount(): Flow<Int>

    @Query("SELECT COALESCE(SUM(downloadedBytes), 0) FROM download WHERE status = 'COMPLETED'")
    fun observeTotalCompletedBytes(): Flow<Long>

    @Query("""
        SELECT COALESCE(SUM(downloadedBytes), 0) FROM download
         WHERE status = 'COMPLETED' AND COALESCE(finishedAt, createdAt) >= :sinceMs
    """)
    fun observeTotalCompletedBytesSince(sinceMs: Long): Flow<Long>

    @Query("SELECT COUNT(*) FROM download WHERE status = 'COMPLETED'")
    fun observeCompletedCount(): Flow<Int>

    @Query("""
        SELECT COUNT(*) FROM download
         WHERE status = 'COMPLETED' AND COALESCE(finishedAt, createdAt) >= :sinceMs
    """)
    fun observeCompletedCountSince(sinceMs: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM download WHERE status = 'FAILED'")
    fun observeFailedCount(): Flow<Int>

    @Query("""
        SELECT COUNT(*) FROM download
         WHERE status = 'FAILED' AND COALESCE(finishedAt, createdAt) >= :sinceMs
    """)
    fun observeFailedCountSince(sinceMs: Long): Flow<Int>

    @Query("SELECT * FROM download WHERE normalizedKey = :key AND status != 'CANCELLED' LIMIT 1")
    suspend fun findByNormalizedKey(key: String): DownloadEntity?

    @Query("""
        SELECT * FROM download
         WHERE normalizedKey = :key AND id < :selfId AND status != 'CANCELLED'
         ORDER BY id ASC LIMIT 1
    """)
    suspend fun findByNormalizedKeyExcluding(key: String, selfId: Long): DownloadEntity?

    @Query("SELECT * FROM download WHERE host = :host AND path = :path AND status != 'CANCELLED'")
    suspend fun findByHostAndPath(host: String, path: String): List<DownloadEntity>

    @Query("SELECT id FROM download")
    suspend fun allIds(): List<Long>

    @Insert
    suspend fun insert(entity: DownloadEntity): Long

    @Insert
    suspend fun insertAll(entities: List<DownloadEntity>): List<Long>

    @Query("DELETE FROM download WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("""
        UPDATE download SET requestedAction = :action
         WHERE id = :id AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
    """)
    suspend fun requestAction(id: Long, action: RequestedAction): Int

    @Query("""
        UPDATE download
           SET status = 'PAUSED', pauseReason = 'USER', requestedAction = 'NONE',
               manualOverride = 0
         WHERE id = :id AND status = 'QUEUED'
    """)
    suspend fun pauseQueuedImmediately(id: Long): Int

    @Query("""
        UPDATE download
           SET requestedAction = 'PAUSE', pauseReason = 'USER', manualOverride = 0
         WHERE id = :id AND status IN ('ACTIVE','VERIFYING','PUBLISHING')
    """)
    suspend fun requestPauseActive(id: Long): Int

    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE', nextRetryAt = NULL, scheduledAt = NULL,
               errorCode = NULL, errorClass = NULL, finishedAt = NULL, retryCount = 0,
               requestedAction = 'RESUME', manualOverride = :manualOverride,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id AND status IN ('PAUSED','QUEUED','FAILED')
    """)
    suspend fun prepareForResume(id: Long, manualOverride: Boolean = true): Int

    @Query("""
        UPDATE download
           SET status = 'CANCELLED', pauseReason = 'NONE', nextRetryAt = NULL, scheduledAt = NULL,
               requestedAction = 'NONE', manualOverride = 0,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id AND status IN ('QUEUED','PAUSED','FAILED')
    """)
    suspend fun cancelIdleImmediately(id: Long): Int

    @Query("""
        UPDATE download
           SET requestedAction = 'CANCEL', manualOverride = 0
         WHERE id = :id AND status IN ('ACTIVE','VERIFYING','PUBLISHING')
    """)
    suspend fun requestCancelActive(id: Long): Int
    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE',
               errorCode = NULL, errorClass = NULL, finishedAt = NULL,
               retryCount = 0, nextRetryAt = NULL, scheduledAt = NULL,
               requestedAction = 'RETRY', manualOverride = :manualOverride,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id
           AND (
                 status IN ('FAILED', 'PAUSED')
              OR (status = 'QUEUED' AND (ownerToken IS NULL OR nextRetryAt IS NOT NULL OR scheduledAt IS NOT NULL))
               )
    """)
    suspend fun requestRetry(id: Long, manualOverride: Boolean = true): Int

    @Query("""
        UPDATE download
           SET requestedAction = 'REVALIDATE', manualOverride = :manualOverride
         WHERE id = :id AND status IN ('FAILED','PAUSED','QUEUED')
    """)
    suspend fun requestRevalidate(id: Long, manualOverride: Boolean = true): Int

    @Query("""
        UPDATE download
           SET requestedAction = 'RESTART', manualOverride = :manualOverride,
               nextRetryAt = NULL, scheduledAt = NULL
         WHERE id = :id AND status IN ('FAILED','CANCELLED','PAUSED','QUEUED','COMPLETED')
    """)
    suspend fun requestRestart(id: Long, manualOverride: Boolean = true): Int

    @Query("UPDATE download SET manualOverride = 0 WHERE id = :id")
    suspend fun clearManualOverride(id: Long): Int

    @Query("SELECT COALESCE(MAX(queueOrder), 0) FROM download")
    suspend fun maxQueueOrder(): Long

    @Query("UPDATE download SET requestedAction = 'NONE' WHERE id = :id AND requestedAction = :handled")
    suspend fun clearHandledAction(id: Long, handled: RequestedAction): Int
    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE',
               errorCode = NULL, errorClass = NULL, finishedAt = NULL,
               retryCount = 0, nextRetryAt = NULL, scheduledAt = NULL,
               requestedAction = 'NONE'
         WHERE id = :id
    """)
    suspend fun transitionToQueuedForCommand(id: Long): Int

    @Query("UPDATE download SET url = :url WHERE id = :id")
    suspend fun updateUrlForRefresh(id: Long, url: String): Int

    @Query("""
        UPDATE download SET fileName = :fileName
         WHERE id = :id AND status IN ('QUEUED', 'PAUSED', 'FAILED')
    """)
    suspend fun updateFileName(id: Long, fileName: String): Int

    @Query("""
        UPDATE download SET fileName = :fileName, mimeType = :mimeType, category = :category,
               totalBytes = :totalBytes, downloadedBytes = :totalBytes
         WHERE id = :id
    """)
    suspend fun updateRemuxedOutput(
        id: Long,
        fileName: String,
        mimeType: String,
        category: FileCategory,
        totalBytes: Long
    ): Int

    @Query("""
        UPDATE download SET priority = :priority
         WHERE id = :id AND status IN ('QUEUED', 'PAUSED', 'FAILED')
    """)
    suspend fun updatePriorityIfEditable(id: Long, priority: DownloadPriority): Int

    @Query("UPDATE download SET queueOrder = :queueOrder WHERE id = :id")
    suspend fun updateQueueOrder(id: Long, queueOrder: Long): Int

    @Transaction
    suspend fun applyQueueOrders(orderedIds: List<Long>, baseOrder: Long) {
        orderedIds.forEachIndexed { index, id ->
            updateQueueOrder(id, baseOrder + index.toLong())
        }
    }

    @Query("""
        UPDATE download SET connectionCount = :count
         WHERE id = :id AND status IN ('QUEUED', 'PAUSED', 'FAILED')
    """)
    suspend fun updateConnectionsIfEditable(id: Long, count: Int): Int

    @Query("""
        UPDATE download SET speedLimitBytesPerSec = :bytesPerSecond
         WHERE id = :id AND status IN ('QUEUED', 'PAUSED', 'FAILED')
    """)
    suspend fun updateSpeedLimitIfEditable(id: Long, bytesPerSecond: Long): Int

    @Query("""
        UPDATE download SET url = :url, finalUrl = NULL, host = :host, path = :path,
               normalizedKey = NULL
         WHERE id = :id AND status IN ('QUEUED', 'PAUSED', 'FAILED')
    """)
    suspend fun updateSourceUrlIfEditable(id: Long, url: String, host: String, path: String): Int

    @Query("""
        UPDATE download
           SET url = :newUrl, finalUrl = NULL, host = :newHost, path = :newPath,
               originPageUrl = COALESCE(:originPageUrl, originPageUrl),
               status = 'QUEUED', requestedAction = 'START', pauseReason = 'NONE',
               manualOverride = 1, retryCount = 0,
               errorCode = NULL, errorClass = NULL, nextRetryAt = NULL, scheduledAt = NULL,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id
    """)
    suspend fun refreshExpiredUrl(
        id: Long,
        newUrl: String,
        newHost: String,
        newPath: String,
        originPageUrl: String? = null
    ): Int

    @Query("""
        UPDATE download
           SET ownerToken = :token, ownerHeartbeatAt = :now, executionHost = :host
         WHERE id = :id
           AND (ownerToken IS NULL OR ownerHeartbeatAt IS NULL OR ownerHeartbeatAt < :staleBefore)
    """)
    suspend fun claimLease(id: Long, token: String, host: ExecutionHost, now: Long, staleBefore: Long): Int

    @Query("UPDATE download SET ownerHeartbeatAt = :now WHERE id = :id AND ownerToken = :token")
    suspend fun heartbeat(id: Long, token: String, now: Long): Int

    @Query("""
        UPDATE download SET ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id AND ownerToken = :token
    """)
    suspend fun releaseLease(id: Long, token: String): Int

    @Query("""
        SELECT * FROM download
         WHERE status = 'ACTIVE' AND (ownerHeartbeatAt IS NULL OR ownerHeartbeatAt < :staleBefore)
    """)
    suspend fun findStaleActive(staleBefore: Long): List<DownloadEntity>

    @Query("""
        SELECT * FROM download
         WHERE status = 'VERIFYING' AND (ownerHeartbeatAt IS NULL OR ownerHeartbeatAt < :staleBefore)
    """)
    suspend fun findStaleVerifying(staleBefore: Long): List<DownloadEntity>

    @Query("""
        SELECT * FROM download
         WHERE (status = 'PUBLISHING' OR finalizationState = 'PUBLISHING')
           AND status NOT IN ('COMPLETED', 'CANCELLED')
           AND (ownerHeartbeatAt IS NULL OR ownerHeartbeatAt < :staleBefore)
    """)
    suspend fun findStalePublishing(staleBefore: Long): List<DownloadEntity>

    @Query("""
        UPDATE download
           SET status = :to, pauseReason = :reason, startedAt = :startedAt,
               ownerToken = :token, ownerHeartbeatAt = :now, executionHost = :host
         WHERE id = :id AND status = :from
    """)
    suspend fun casToActive(
        id: Long,
        from: DownloadStatus,
        to: DownloadStatus,
        reason: PauseReason,
        startedAt: Long,
        token: String,
        host: ExecutionHost,
        now: Long
    ): Int

    @Query("""
        UPDATE download
           SET status = :to, pauseReason = :reason,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id AND status = :from
    """)
    suspend fun casStatus(id: Long, from: DownloadStatus, to: DownloadStatus, reason: PauseReason): Int

    @Query("""
        UPDATE download
           SET status = :to, pauseReason = :reason,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id AND status = :from AND ownerToken = :token
    """)
    suspend fun casStatusForLease(
        id: Long,
        from: DownloadStatus,
        to: DownloadStatus,
        reason: PauseReason,
        token: String
    ): Int

    @Query("""
        UPDATE download
           SET status = :to, pauseReason = :reason,
               ownerHeartbeatAt = :now
         WHERE id = :id AND status = :from AND ownerToken = :token
    """)
    suspend fun casActiveStage(
        id: Long,
        from: DownloadStatus,
        to: DownloadStatus,
        reason: PauseReason,
        token: String,
        now: Long
    ): Int

    @Query("""
        UPDATE download
           SET status = :to, pauseReason = :reason,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id
           AND status = :from
           AND ((:expectedToken IS NULL AND ownerToken IS NULL) OR ownerToken = :expectedToken)
    """)
    suspend fun casStatusIfTokenMatches(
        id: Long,
        from: DownloadStatus,
        to: DownloadStatus,
        reason: PauseReason,
        expectedToken: String?
    ): Int

    @Query("""
        UPDATE download
           SET status = :to, errorCode = :code, errorClass = :errorClass,
               finishedAt = :finishedAt, retryCount = :retryCount, nextRetryAt = :nextRetryAt,
               manualOverride = CASE WHEN :to IN ('FAILED','CANCELLED') THEN 0 ELSE manualOverride END,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
    """)
    suspend fun casToFailed(
        id: Long,
        to: DownloadStatus,
        code: String?,
        errorClass: ErrorClass?,
        finishedAt: Long?,
        retryCount: Int,
        nextRetryAt: Long?
    ): Int

    @Query("""
        UPDATE download
           SET status = :to, errorCode = :code, errorClass = :errorClass,
               finishedAt = :finishedAt, retryCount = :retryCount, nextRetryAt = :nextRetryAt,
               manualOverride = CASE WHEN :to IN ('FAILED','CANCELLED') THEN 0 ELSE manualOverride END,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id
           AND ownerToken = :token
           AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
    """)
    suspend fun casToFailedForLease(
        id: Long,
        token: String,
        to: DownloadStatus,
        code: String?,
        errorClass: ErrorClass?,
        finishedAt: Long?,
        retryCount: Int,
        nextRetryAt: Long?
    ): Int

    @Query("""
        UPDATE download
           SET status = 'COMPLETED', finishedAt = :finishedAt, actualSha256 = :actualSha256,
               errorCode = NULL, errorClass = NULL, nextRetryAt = NULL, requestedAction = 'NONE',
               manualOverride = 0,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id
           AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
           AND requestedAction != 'CANCEL'
    """)
    suspend fun casToCompleted(id: Long, finishedAt: Long, actualSha256: String?): Int

    @Query("""
        UPDATE download
           SET status = 'COMPLETED', finishedAt = :finishedAt, actualSha256 = :actualSha256,
               finalizationState = 'PUBLISHED', publishTargetUri = :publishTargetUri, publishTempName = NULL,
               errorCode = NULL, errorClass = NULL, nextRetryAt = NULL, requestedAction = 'NONE',
               manualOverride = 0,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id
           AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
           AND requestedAction != 'CANCEL'
    """)
    suspend fun casToCompletedPublished(
        id: Long,
        finishedAt: Long,
        actualSha256: String?,
        publishTargetUri: String
    ): Int

    @Query("""
        UPDATE download
           SET status = 'COMPLETED', finishedAt = :finishedAt, actualSha256 = :actualSha256,
               finalizationState = 'PUBLISHED', publishTargetUri = :publishTargetUri, publishTempName = NULL,
               errorCode = NULL, errorClass = NULL, nextRetryAt = NULL, requestedAction = 'NONE',
               manualOverride = 0,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id = :id
           AND ownerToken = :token
           AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
           AND requestedAction != 'CANCEL'
    """)
    suspend fun casToCompletedPublishedForLease(
        id: Long,
        token: String,
        finishedAt: Long,
        actualSha256: String?,
        publishTargetUri: String
    ): Int

    @Query("UPDATE download SET downloadedBytes = :bytes WHERE id = :id AND ownerToken = :token")
    suspend fun updateProgress(id: Long, bytes: Long, token: String): Int

    @Query("UPDATE download SET activeDurationMs = activeDurationMs + :deltaMs WHERE id = :id")
    suspend fun addActiveDuration(id: Long, deltaMs: Long): Int

    @Query("""
        UPDATE download SET finalizationState = :state, publishTargetUri = :targetUri,
               publishTempName = :tempName
         WHERE id = :id
    """)
    suspend fun updateFinalization(id: Long, state: FinalizationState, targetUri: String?, tempName: String?): Int

    @Query("""
        UPDATE download SET finalizationState = :state, publishTargetUri = :targetUri,
               publishTempName = :tempName
         WHERE id = :id
           AND ownerToken = :token
           AND status NOT IN ('COMPLETED','CANCELLED')
    """)
    suspend fun updateFinalizationForLease(
        id: Long,
        token: String,
        state: FinalizationState,
        targetUri: String?,
        tempName: String?
    ): Int

    @Query("""
        UPDATE download
           SET totalBytes = :totalBytes
         WHERE id = :id AND totalBytes IS NULL
    """)
    suspend fun applyLightweightHeadProbe(id: Long, totalBytes: Long): Int

    @Query("""
        UPDATE download
           SET totalBytes = :totalBytes, mimeType = :mimeType, fileName = :fileName,
               finalUrl = :finalUrl, supportsRange = :supportsRange, validatorType = :validatorType,
               eTag = :eTag, lastModified = :lastModified, normalizedKey = :normalizedKey,
               category = :category
         WHERE id = :id
    """)
    suspend fun applyProbeResult(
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
    ): Int

    @Query("UPDATE download SET validatorType = 'NONE', supportsRange = 0, connectionCount = 1 WHERE id = :id")
    suspend fun markUnsegmentable(id: Long): Int

    @Query("""
        UPDATE download
           SET downloadedBytes = 0, totalBytes = NULL, normalizedKey = NULL,
               eTag = NULL, lastModified = NULL, supportsRange = 0,
               validatorType = 'NONE', finalUrl = NULL, actualSha256 = NULL,
               errorCode = NULL, errorClass = NULL, nextRetryAt = NULL, scheduledAt = NULL,
               retryCount = 0, finishedAt = NULL, activeDurationMs = 0,
               finalizationState = 'NONE', publishTargetUri = NULL, publishTempName = NULL
         WHERE id = :id
    """)
    suspend fun resetForRestart(id: Long): Int

    @Query("""
        UPDATE download
           SET totalBytes = NULL, normalizedKey = NULL, eTag = NULL, lastModified = NULL,
               supportsRange = 0, validatorType = 'NONE', finalUrl = NULL,
               errorCode = NULL, errorClass = NULL, nextRetryAt = NULL, finishedAt = NULL
         WHERE id = :id
    """)
    suspend fun resetForRevalidate(id: Long): Int

    @Query("""
        SELECT * FROM download
         WHERE (
                 (status = 'QUEUED' AND (nextRetryAt IS NULL OR nextRetryAt <= :now))
              OR (status = 'PAUSED' AND requestedAction IN ('RESUME','START','RETRY','REVALIDATE','RESTART'))
              OR (status = 'FAILED' AND requestedAction IN ('RETRY','REVALIDATE','RESTART'))
              OR (status IN ('CANCELLED','COMPLETED') AND requestedAction = 'RESTART')
               )
           AND (scheduledAt IS NULL OR scheduledAt <= :now)
         ORDER BY manualOverride DESC, queueOrder ASC, createdAt ASC
         LIMIT :limit
    """)
    suspend fun nextDispatchable(now: Long, limit: Int): List<DownloadEntity>

    @Query("""
        SELECT * FROM download
         WHERE manualOverride = 1
           AND (
                 (status = 'QUEUED' AND (nextRetryAt IS NULL OR nextRetryAt <= :now))
              OR (status = 'PAUSED' AND requestedAction IN ('RESUME','START','RETRY','REVALIDATE','RESTART'))
              OR (status = 'FAILED' AND requestedAction IN ('RETRY','REVALIDATE','RESTART'))
              OR (status IN ('CANCELLED','COMPLETED') AND requestedAction = 'RESTART')
               )
           AND (scheduledAt IS NULL OR scheduledAt <= :now)
         ORDER BY queueOrder ASC, createdAt ASC
         LIMIT :limit
    """)
    suspend fun nextManualOverrideDispatchable(now: Long, limit: Int): List<DownloadEntity>

    @Query("""
        SELECT COUNT(*) FROM download
         WHERE manualOverride = 1
           AND (
                 status = 'ACTIVE'
              OR (
                  (
                      (status = 'QUEUED' AND (nextRetryAt IS NULL OR nextRetryAt <= :now))
                   OR (status = 'PAUSED' AND requestedAction IN ('RESUME','START','RETRY','REVALIDATE','RESTART'))
                   OR (status = 'FAILED' AND requestedAction IN ('RETRY','REVALIDATE','RESTART'))
                   OR (status IN ('CANCELLED','COMPLETED') AND requestedAction = 'RESTART')
                  )
                  AND (scheduledAt IS NULL OR scheduledAt <= :now)
              )
           )
    """)
    suspend fun manualOverrideRunnableCount(now: Long): Int

    @Query("""
        SELECT * FROM download
         WHERE status = 'ACTIVE'
           AND (CASE priority WHEN 'HIGH' THEN 3 WHEN 'NORMAL' THEN 2 WHEN 'LOW' THEN 1 ELSE 0 END)
               <= (CASE :belowOrEqual WHEN 'HIGH' THEN 3 WHEN 'NORMAL' THEN 2 WHEN 'LOW' THEN 1 ELSE 0 END)
         ORDER BY CASE priority WHEN 'HIGH' THEN 3 WHEN 'NORMAL' THEN 2 WHEN 'LOW' THEN 1 ELSE 0 END ASC,
                  startedAt DESC
         LIMIT 1
    """)
    suspend fun preemptionCandidate(belowOrEqual: DownloadPriority): DownloadEntity?

    @Query("""
        SELECT COUNT(*) FROM download
         WHERE status IN ('ACTIVE','VERIFYING','PUBLISHING')
            OR (
                (
                    (status = 'QUEUED' AND (nextRetryAt IS NULL OR nextRetryAt <= :now))
                 OR (status = 'PAUSED' AND requestedAction IN ('RESUME','START','RETRY','REVALIDATE','RESTART'))
                 OR (status = 'FAILED' AND requestedAction IN ('RETRY','REVALIDATE','RESTART'))
                 OR (status IN ('CANCELLED','COMPLETED') AND requestedAction = 'RESTART')
                )
                AND (scheduledAt IS NULL OR scheduledAt <= :now)
            )
    """)
    suspend fun runnableWorkCount(now: Long): Int

    @Query("""
        SELECT * FROM download
         WHERE status IN ('ACTIVE','VERIFYING','PUBLISHING')
         ORDER BY CASE priority WHEN 'HIGH' THEN 3 WHEN 'NORMAL' THEN 2 WHEN 'LOW' THEN 1 ELSE 0 END DESC,
                  startedAt ASC
    """)
    fun observeHostVisible(): Flow<List<DownloadEntity>>

    @Query("""
        SELECT * FROM download
         WHERE status = 'QUEUED'
           AND (scheduledAt IS NULL OR scheduledAt <= :now)
           AND (nextRetryAt IS NULL OR nextRetryAt <= :now)
         ORDER BY queueOrder ASC, createdAt ASC
    """)
    suspend fun dueQueuedRows(now: Long): List<DownloadEntity>

    @Query("""
        SELECT * FROM download
         WHERE status IN ('ACTIVE','PAUSED','FAILED','QUEUED','VERIFYING','PUBLISHING')
            OR (status IN ('COMPLETED','CANCELLED') AND requestedAction != 'NONE')
         ORDER BY queueOrder ASC, createdAt ASC
    """)
    suspend fun commandableRows(): List<DownloadEntity>

    @Query("""
        SELECT COALESCE(
            SUM(
                CASE
                    WHEN totalBytes IS NULL THEN 0
                    WHEN totalBytes > downloadedBytes THEN totalBytes - downloadedBytes
                    ELSE 0
                END
            ),
            0
        )
        FROM download
        WHERE status IN ('QUEUED','ACTIVE')
    """)
    suspend fun estimatedRemainingBytes(): Long

    @Query("""
        SELECT * FROM download
         WHERE (status = 'FAILED')
            OR (status = 'PAUSED' AND pauseReason IN ('SYSTEM','PREEMPTED','NETWORK','BATTERY'))
         ORDER BY
           CASE WHEN status = 'FAILED' THEN 0 ELSE 1 END,
           finishedAt DESC, createdAt DESC
    """)
    fun observeRecoveryItems(): Flow<List<DownloadEntity>>

    @Query("SELECT DISTINCT category FROM download WHERE status != 'CANCELLED'")
    fun observeDistinctCategories(): Flow<List<FileCategory>>

    @Query("""
        SELECT * FROM download
         WHERE status = 'COMPLETED'
           AND (:category = 'ALL' OR category = :category)
         ORDER BY
           CASE WHEN :sort = 'NAME_ASC' THEN LOWER(fileName) END ASC,
           CASE WHEN :sort = 'NAME_DESC' THEN LOWER(fileName) END DESC,
           CASE WHEN :sort = 'DATE_DESC' THEN finishedAt END DESC,
           CASE WHEN :sort = 'SIZE_DESC' THEN COALESCE(totalBytes, downloadedBytes) END DESC,
           finishedAt DESC
    """)
    fun observeCompletedFiltered(category: String, sort: String): Flow<List<DownloadEntity>>

    @Query("""
        SELECT * FROM download
         WHERE status = 'COMPLETED' AND destinationTreeUri IS NULL
    """)
    suspend fun findCompletedInPrivateStorage(): List<DownloadEntity>

    @Query("""
        UPDATE download
           SET destinationTreeUri = :treeUri,
               finalizationState = 'PUBLISHED',
               publishTargetUri = :targetUri,
               publishTempName = NULL
         WHERE id = :id
    """)
    suspend fun markMigratedToTree(id: Long, treeUri: String, targetUri: String?): Int

    // --- Quota & Smart Scheduler Batch Transitions ---

    @Query("""
        UPDATE download
           SET status = 'PAUSED', pauseReason = :reason, requestedAction = 'NONE',
               manualOverride = 0
         WHERE status = 'QUEUED'
    """)
    suspend fun pauseAllQueuedWithReason(reason: PauseReason): Int

    @Query("""
        UPDATE download
           SET status = 'PAUSED', pauseReason = 'SCHEDULE_WINDOW', requestedAction = 'NONE'
         WHERE status = 'QUEUED' AND manualOverride = 0
    """)
    suspend fun pauseNonManualQueuedForSchedule(): Int

    @Query("""
        UPDATE download
           SET requestedAction = 'PAUSE', pauseReason = 'USER', manualOverride = 0
         WHERE status IN ('ACTIVE','VERIFYING','PUBLISHING')
    """)
    suspend fun requestPauseAllActive(): Int

    @Query("SELECT id FROM download WHERE status IN ('ACTIVE','VERIFYING','PUBLISHING')")
    suspend fun activeTransferIds(): List<Long>

    @Query("SELECT id FROM download WHERE status IN ('ACTIVE','VERIFYING','PUBLISHING') AND manualOverride = 0")
    suspend fun activeNonManualTransferIds(): List<Long>

    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE', nextRetryAt = NULL,
               errorCode = NULL, errorClass = NULL, requestedAction = 'RESUME',
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE status = 'PAUSED' AND pauseReason = :reason
    """)
    suspend fun resumePausedByReason(reason: PauseReason): Int

    @Query("SELECT * FROM download WHERE status = 'PAUSED' AND pauseReason = :reason")
    suspend fun pausedRowsByReason(reason: PauseReason): List<DownloadEntity>

    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE', nextRetryAt = NULL,
               errorCode = NULL, errorClass = NULL, requestedAction = 'RESUME',
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id IN (:ids) AND status = 'PAUSED' AND pauseReason = :reason
    """)
    suspend fun resumePausedByIds(ids: List<Long>, reason: PauseReason): Int

    @Query("""
        UPDATE download
           SET status = 'PAUSED', pauseReason = :reason, requestedAction = 'NONE',
               manualOverride = 0
         WHERE id IN (:ids) AND status = 'QUEUED'
    """)
    suspend fun pauseQueuedByIds(ids: List<Long>, reason: PauseReason): Int

    @Query("""
        UPDATE download
           SET requestedAction = 'PAUSE', pauseReason = 'USER', manualOverride = 0
         WHERE id IN (:ids) AND status IN ('ACTIVE','VERIFYING','PUBLISHING')
    """)
    suspend fun requestPauseActiveByIds(ids: List<Long>): Int
    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE', nextRetryAt = NULL, scheduledAt = NULL,
               errorCode = NULL, errorClass = NULL, finishedAt = NULL, retryCount = 0,
               requestedAction = 'RESUME', manualOverride = :manualOverride,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id IN (:ids) AND status IN ('PAUSED','QUEUED','FAILED')
    """)
    suspend fun prepareForResumeByIds(ids: List<Long>, manualOverride: Boolean = true): Int

    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE', nextRetryAt = NULL, scheduledAt = NULL,
               errorCode = NULL, errorClass = NULL, requestedAction = 'RESUME',
               manualOverride = :manualOverride,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE status = 'PAUSED'
    """)
    suspend fun resumeAllPaused(manualOverride: Boolean = false): Int

    @Query("""
        UPDATE download
           SET status = 'QUEUED', pauseReason = 'NONE', nextRetryAt = NULL, scheduledAt = NULL,
               errorCode = NULL, errorClass = NULL, requestedAction = 'RESUME',
               manualOverride = :manualOverride,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE status = 'PAUSED' AND pauseReason != 'SCHEDULE_WINDOW'
    """)
    suspend fun resumeAllUserPaused(manualOverride: Boolean = false): Int

    @Query("""
        UPDATE download
           SET status = 'PAUSED', pauseReason = 'SCHEDULE_WINDOW', requestedAction = 'NONE',
               manualOverride = 0,
               nextRetryAt = NULL, scheduledAt = NULL, errorCode = NULL, errorClass = NULL,
               ownerToken = NULL, ownerHeartbeatAt = NULL, executionHost = 'NONE'
         WHERE id IN (:ids) AND status IN ('QUEUED', 'PAUSED', 'FAILED')
    """)
    suspend fun scheduleIdleByIds(ids: List<Long>): Int

    @Query("""
        UPDATE download
           SET requestedAction = 'PAUSE', pauseReason = 'SCHEDULE_WINDOW', manualOverride = 0
         WHERE id IN (:ids) AND status IN ('ACTIVE', 'VERIFYING', 'PUBLISHING')
    """)
    suspend fun requestScheduleActiveByIds(ids: List<Long>): Int

    @Query("""
        UPDATE download
           SET pauseReason = 'USER'
         WHERE id IN (:ids) AND status = 'PAUSED' AND pauseReason = 'SCHEDULE_WINDOW'
    """)
    suspend fun unscheduleByIds(ids: List<Long>): Int

    @Query("""
        UPDATE download
           SET pauseReason = 'USER'
         WHERE status = 'PAUSED' AND pauseReason = 'SCHEDULE_WINDOW'
    """)
    suspend fun convertSchedulePausedToUser(): Int

    @Query("""
        SELECT id FROM download
         WHERE requestedAction IN ('PAUSE', 'CANCEL')
           AND status NOT IN ('COMPLETED', 'CANCELLED')
    """)
    suspend fun pendingStopCommandIds(): List<Long>

    @Query("""
        SELECT COUNT(*) FROM download
         WHERE status IN ('QUEUED', 'ACTIVE', 'VERIFYING', 'PUBLISHING')
    """)
    suspend fun pendingQueueCount(): Int
}

@Dao
abstract class SegmentDao {

    @Query("SELECT * FROM download_segment WHERE downloadId = :downloadId ORDER BY `index` ASC")
    abstract suspend fun getForDownload(downloadId: Long): List<DownloadSegmentEntity>

    @Query("SELECT * FROM download_segment WHERE downloadId = :downloadId ORDER BY `index` ASC")
    abstract fun observeForDownload(downloadId: Long): Flow<List<DownloadSegmentEntity>>

    @Insert
    abstract suspend fun insertAll(segments: List<DownloadSegmentEntity>)

    @Insert
    abstract suspend fun insert(segment: DownloadSegmentEntity): Long

    @Query("""
        UPDATE download_segment
           SET currentByte = CASE WHEN :currentByte > currentByte THEN :currentByte ELSE currentByte END
         WHERE id = :id
    """)
    abstract suspend fun updateProgress(id: Long, currentByte: Long)

    @Query("UPDATE download_segment SET status = :status WHERE id = :id")
    abstract suspend fun updateStatus(id: Long, status: SegmentStatus)

    @Query("""
        UPDATE download_segment
           SET currentByte = CASE WHEN :currentByte > currentByte THEN :currentByte ELSE currentByte END,
               status = 'DONE'
         WHERE id = :id
    """)
    abstract suspend fun markDone(id: Long, currentByte: Long)

    @Query("""
        UPDATE download_segment
           SET endByte = :newEnd
         WHERE id = :id AND endByte = :expectedEnd AND currentByte <= :newEnd
    """)
    abstract suspend fun shrinkEndByteIfSafe(id: Long, newEnd: Long, expectedEnd: Long): Int

    @Query("""
        SELECT COALESCE(SUM(CASE WHEN currentByte > startByte THEN currentByte - startByte ELSE 0 END), 0)
          FROM download_segment
         WHERE downloadId = :downloadId
    """)
    abstract suspend fun totalDownloadedBytes(downloadId: Long): Long

    @Query("SELECT MAX(`index`) FROM download_segment WHERE downloadId = :downloadId")
    abstract suspend fun maxIndex(downloadId: Long): Int?

    @Query("SELECT COUNT(*) FROM download_segment WHERE downloadId = :downloadId")
    abstract suspend fun count(downloadId: Long): Int

    @Query("DELETE FROM download_segment WHERE downloadId = :downloadId")
    abstract suspend fun deleteForDownload(downloadId: Long)

    data class SegmentOffset(val id: Long, val currentByte: Long)
    data class SplitResult(val newRowId: Long, val index: Int)

    @Transaction
    open suspend fun flushOffsets(offsets: List<SegmentOffset>) {
        offsets.forEach { updateProgress(it.id, it.currentByte) }
    }

    @Transaction
    open suspend fun splitSegmentAtomic(
        downloadId: Long,
        donorRowId: Long,
        donorIndex: Int,
        newDonorEnd: Long,
        expectedDonorEnd: Long,
        newStartByte: Long,
        newEndByte: Long
    ): SplitResult? {
        val shrunk = shrinkEndByteIfSafe(donorRowId, newDonorEnd, expectedDonorEnd)
        if (shrunk == 0) return null
        val nextIndex = (maxIndex(downloadId) ?: donorIndex) + 1
        val newRowId = insert(
            DownloadSegmentEntity(
                downloadId = downloadId,
                index = nextIndex,
                startByte = newStartByte,
                endByte = newEndByte,
                currentByte = newStartByte,
                status = SegmentStatus.PENDING
            )
        )
        return SplitResult(newRowId, nextIndex)
    }
}

@Dao
interface RequestContextDao {
    @Query("SELECT * FROM request_context WHERE downloadId = :downloadId LIMIT 1")
    suspend fun get(downloadId: Long): RequestContextEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RequestContextEntity): Long

    @Query("DELETE FROM request_context WHERE downloadId = :downloadId")
    suspend fun purge(downloadId: Long): Int

    @Query("""
        DELETE FROM request_context
         WHERE downloadId IN (
            SELECT id FROM download WHERE status IN ('COMPLETED','FAILED','CANCELLED')
         )
    """)
    suspend fun purgeOrphans(): Int

    @Query("DELETE FROM request_context")
    suspend fun purgeAll()
}

data class NetworkUsageRow(
    val networkType: NetworkType,
    val totalBytes: Long
)

data class AggregateRow(
    val downloadId: Long,
    val networkType: NetworkType,
    val minuteBucket: Long,
    val avgBps: Long,
    val sumDelta: Long
)

@Dao
abstract class AnalyticsDao {

    @Insert
    abstract suspend fun insertSample(sample: SpeedSampleEntity)

    @Insert
    abstract suspend fun insertSamples(samples: List<SpeedSampleEntity>)

    @Insert
    abstract suspend fun insertEvent(event: DownloadEventLogEntity): Long

    @Query("DELETE FROM speed_sample WHERE timestamp < :before AND granularity = :granularity")
    abstract suspend fun deleteSamplesBefore(before: Long, granularity: SampleGranularity): Int

    @Query("DELETE FROM speed_sample WHERE timestamp < :beforeEpochMs")
    abstract suspend fun purgeAllSamplesBefore(beforeEpochMs: Long): Int

    @Query("""
        SELECT * FROM speed_sample
         WHERE timestamp < :olderThan AND granularity = 'SECOND'
         ORDER BY downloadId, timestamp ASC
    """)
    abstract suspend fun getSecondSamplesOlderThan(olderThan: Long): List<SpeedSampleEntity>

    @Query("""
        SELECT downloadId,
               networkType,
               (timestamp / 60000) * 60000 AS minuteBucket,
               CAST(AVG(bytesPerSecond) AS INTEGER) AS avgBps,
               COALESCE(SUM(bytesDelta), 0) AS sumDelta
          FROM speed_sample
         WHERE granularity = 'SECOND'
           AND timestamp < :beforeEpochMs
         GROUP BY downloadId, networkType, minuteBucket
    """)
    abstract suspend fun aggregateCandidates(beforeEpochMs: Long): List<AggregateRow>

    @Transaction
    open suspend fun rollupSecondSamplesToMinutes(olderThanMs: Long) {
        val aggregates = aggregateCandidates(olderThanMs)
        if (aggregates.isNotEmpty()) {
            val minuteSamples = aggregates.map { row ->
                SpeedSampleEntity(
                    downloadId = row.downloadId,
                    timestamp = row.minuteBucket,
                    bytesPerSecond = row.avgBps,
                    bytesDelta = row.sumDelta,
                    networkType = row.networkType,
                    granularity = SampleGranularity.MINUTE
                )
            }
            insertSamples(minuteSamples)
        }
        deleteSamplesBefore(olderThanMs, SampleGranularity.SECOND)
    }

    @Query("""
        SELECT * FROM (
            SELECT * FROM speed_sample
             WHERE downloadId = :downloadId
               AND granularity = :granularity
             ORDER BY timestamp DESC
             LIMIT :limit
        )
        ORDER BY timestamp ASC
    """)
    abstract suspend fun speedHistory(
        downloadId: Long,
        granularity: SampleGranularity,
        limit: Int = MAX_CHART_POINTS
    ): List<SpeedSampleEntity>

    @Query("""
        SELECT * FROM (
            SELECT * FROM speed_sample
             WHERE downloadId = :downloadId
             ORDER BY timestamp DESC
             LIMIT 300
        )
        ORDER BY timestamp ASC
    """)
    abstract fun observeSamplesForDownload(downloadId: Long): Flow<List<SpeedSampleEntity>>

    @Query("""
        SELECT COALESCE(AVG(bytesPerSecond), 0)
          FROM speed_sample
         WHERE downloadId = :downloadId AND timestamp BETWEEN :from AND :to
    """)
    abstract suspend fun averageSpeed(downloadId: Long, from: Long, to: Long): Long

    @Query("SELECT COALESCE(MAX(bytesPerSecond), 0) FROM speed_sample")
    abstract fun observeOverallPeakSpeed(): Flow<Long>

    @Query("SELECT COALESCE(MAX(bytesPerSecond), 0) FROM speed_sample WHERE timestamp >= :sinceMs")
    abstract fun observePeakSpeedSince(sinceMs: Long): Flow<Long>

    @Query("SELECT COALESCE(AVG(bytesPerSecond), 0) FROM speed_sample WHERE bytesPerSecond > 0")
    abstract fun observeOverallAverageSpeed(): Flow<Long>

    @Query("""
        SELECT COALESCE(AVG(bytesPerSecond), 0) FROM speed_sample
         WHERE bytesPerSecond > 0 AND timestamp >= :sinceMs
    """)
    abstract fun observeAverageSpeedSince(sinceMs: Long): Flow<Long>

    @Query("SELECT networkType, COALESCE(SUM(bytesDelta), 0) AS totalBytes FROM speed_sample GROUP BY networkType")
    abstract fun observeBytesByNetworkType(): Flow<List<NetworkUsageRow>>

    @Query("""
        SELECT networkType, COALESCE(SUM(bytesDelta), 0) AS totalBytes
          FROM speed_sample
         WHERE timestamp >= :sinceMs
         GROUP BY networkType
    """)
    abstract fun observeBytesByNetworkTypeSince(sinceMs: Long): Flow<List<NetworkUsageRow>>

    @Query("DELETE FROM speed_sample")
    abstract suspend fun clearAllSamples(): Int

    @Query("SELECT * FROM download_event_log ORDER BY timestamp DESC")
    abstract fun pagedEventLog(): PagingSource<Int, DownloadEventLogEntity>

    @Query("SELECT * FROM download_event_log WHERE downloadId = :downloadId ORDER BY timestamp DESC")
    abstract fun pagedEventLogForDownload(downloadId: Long): PagingSource<Int, DownloadEventLogEntity>

    @Query("SELECT * FROM download_event_log ORDER BY timestamp DESC LIMIT :limit OFFSET :offset")
    abstract suspend fun getEventsPaged(limit: Int, offset: Int): List<DownloadEventLogEntity>

    @Query("SELECT * FROM download_event_log ORDER BY timestamp DESC LIMIT :limit")
    abstract fun observeRecentEvents(limit: Int = 200): Flow<List<DownloadEventLogEntity>>

    @Query("DELETE FROM download_event_log WHERE timestamp < :before")
    abstract suspend fun deleteEventsBefore(before: Long): Int

    @Query("DELETE FROM download_event_log")
    abstract suspend fun clearAllEvents(): Int

    companion object {
        const val MAX_CHART_POINTS = 300
    }
}

@Dao
interface ThemeProfileDao {
    @Query("SELECT * FROM theme_profile ORDER BY isBuiltIn DESC, updatedAt DESC")
    fun observeAll(): Flow<List<ThemeProfileEntity>>

    @Query("SELECT * FROM theme_profile WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ThemeProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: ThemeProfileEntity)

    @Query("DELETE FROM theme_profile WHERE id = :id AND isBuiltIn = 0")
    suspend fun deleteCustomById(id: String)
}

@Dao
interface BrowserDao {
    // Bookmarks
    @Query("SELECT * FROM browser_bookmark ORDER BY createdAt DESC")
    fun observeBookmarks(): Flow<List<BookmarkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity): Long

    @Query("DELETE FROM browser_bookmark WHERE id = :id")
    suspend fun deleteBookmark(id: Long)

    @Query("DELETE FROM browser_bookmark WHERE url = :url")
    suspend fun deleteBookmarkByUrl(url: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM browser_bookmark WHERE url = :url)")
    suspend fun isBookmarked(url: String): Boolean

    // History (never written from private tabs)
    @Query("SELECT * FROM browser_history ORDER BY visitedAt DESC LIMIT 500")
    fun observeHistory(): Flow<List<BrowserHistoryEntity>>

    @Query("SELECT * FROM browser_history ORDER BY visitedAt DESC LIMIT :limit")
    fun observeHistoryLimited(limit: Int): Flow<List<BrowserHistoryEntity>>

    @Insert
    suspend fun insertHistory(entry: BrowserHistoryEntity): Long

    @Query("DELETE FROM browser_history WHERE visitedAt < :before")
    suspend fun deleteHistoryBefore(before: Long): Int

    @Query("DELETE FROM browser_history")
    suspend fun clearHistory(): Int

    // Tab State Persistence
    @Query("SELECT * FROM browser_tab ORDER BY position ASC")
    suspend fun loadTabs(): List<BrowserTabEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTab(tab: BrowserTabEntity): Long

    @Query("DELETE FROM browser_tab WHERE id = :id")
    suspend fun deleteTab(id: Long): Int

    @Query("DELETE FROM browser_tab")
    suspend fun clearTabs(): Int

    @Transaction
    suspend fun replaceAllTabs(tabs: List<BrowserTabEntity>) {
        clearTabs()
        tabs.forEach { upsertTab(it) }
    }
}

@Dao
abstract class CheckpointDao {

    data class DownloadProgress(
        val downloadId: Long,
        val downloadedBytes: Long,
        val ownerToken: String?
    )

    data class SegmentProgress(
        val segmentId: Long,
        val currentByte: Long
    )

    @Query("""
        UPDATE download
           SET downloadedBytes = :downloadedBytes
         WHERE id = :downloadId
           AND (:ownerToken IS NULL OR ownerToken = :ownerToken)
    """)
    protected abstract suspend fun updateDownload(
        downloadId: Long,
        downloadedBytes: Long,
        ownerToken: String?
    ): Int

    @Query("""
        UPDATE download_segment
           SET currentByte = CASE WHEN :currentByte > currentByte THEN :currentByte ELSE currentByte END
         WHERE id = :segmentId
    """)
    protected abstract suspend fun updateSegment(
        segmentId: Long,
        currentByte: Long
    ): Int

    @Transaction
    open suspend fun checkpoint(
        downloads: List<DownloadProgress>,
        segments: List<SegmentProgress>
    ) {
        downloads.forEach {
            updateDownload(it.downloadId, it.downloadedBytes, it.ownerToken)
        }
        segments.forEach {
            updateSegment(it.segmentId, it.currentByte)
        }
    }
}