package com.udm.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface TorrentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(task: TorrentTaskEntity)

    @Update
    suspend fun update(task: TorrentTaskEntity)

    @Query("SELECT * FROM torrent_task WHERE downloadId = :downloadId LIMIT 1")
    suspend fun getByDownloadId(downloadId: Long): TorrentTaskEntity?

    @Query("SELECT * FROM torrent_task WHERE downloadId = :downloadId LIMIT 1")
    fun observeByDownloadId(downloadId: Long): Flow<TorrentTaskEntity?>

    @Query("SELECT * FROM torrent_task ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<TorrentTaskEntity>>

    @Query("SELECT * FROM torrent_task WHERE infoHash = :infoHash ORDER BY updatedAt DESC")
    suspend fun findByInfoHash(infoHash: String): List<TorrentTaskEntity>

    @Query("SELECT * FROM torrent_task WHERE torrentPhase IN (:phases)")
    suspend fun getByPhases(phases: List<String>): List<TorrentTaskEntity>

    @Query("SELECT downloadId FROM torrent_task")
    fun observeTorrentDownloadIds(): Flow<List<Long>>

    @Query(
        """
        UPDATE torrent_task
        SET torrentPhase = :phase,
            uploadedBytes = :uploadedBytes,
            downloadRateBytesPerSec = :downloadRate,
            uploadRateBytesPerSec = :uploadRate,
            seeders = :seeders,
            peers = :peers,
            updatedAt = :updatedAt
        WHERE downloadId = :downloadId
        """
    )
    suspend fun updateLiveStats(
        downloadId: Long,
        phase: String,
        uploadedBytes: Long,
        downloadRate: Long,
        uploadRate: Long,
        seeders: Int,
        peers: Int,
        updatedAt: Long
    )

    @Query(
        """
        UPDATE torrent_task
        SET torrentPhase = :phase,
            updatedAt = :updatedAt
        WHERE downloadId = :downloadId
        """
    )
    suspend fun updatePhase(downloadId: Long, phase: String, updatedAt: Long)

    @Query(
        """
        UPDATE torrent_task
        SET selectedFilesJson = :selectedFilesJson,
            selectedBytes = :selectedBytes,
            selectedFileCount = :selectedFileCount,
            totalTorrentBytes = :totalTorrentBytes,
            fileCount = :fileCount,
            updatedAt = :updatedAt
        WHERE downloadId = :downloadId
        """
    )
    suspend fun updateFileSelection(
        downloadId: Long,
        selectedFilesJson: String,
        selectedBytes: Long,
        selectedFileCount: Int,
        totalTorrentBytes: Long,
        fileCount: Int,
        updatedAt: Long
    )

    @Query(
        """
        UPDATE torrent_task
        SET stopSeedingOnComplete = :stopSeedingOnComplete,
            shareRatioLimit = :shareRatioLimit,
            downloadLimitBytesPerSec = :downloadLimitBytesPerSec,
            uploadLimitBytesPerSec = :uploadLimitBytesPerSec,
            wifiOnlyOverride = :wifiOnlyOverride,
            sequentialDownload = :sequentialDownload,
            updatedAt = :updatedAt
        WHERE downloadId = :downloadId
        """
    )
    suspend fun updateTaskPolicy(
        downloadId: Long,
        stopSeedingOnComplete: Boolean,
        shareRatioLimit: Float,
        downloadLimitBytesPerSec: Long,
        uploadLimitBytesPerSec: Long,
        wifiOnlyOverride: Boolean?,
        sequentialDownload: Boolean,
        updatedAt: Long
    )

    @Query(
        """
        UPDATE torrent_task
        SET isPublished = :isPublished,
            torrentPhase = :phase,
            updatedAt = :updatedAt
        WHERE downloadId = :downloadId
        """
    )
    suspend fun markPublished(
        downloadId: Long,
        isPublished: Boolean,
        phase: String,
        updatedAt: Long
    )

    @Query("DELETE FROM torrent_task WHERE downloadId = :downloadId")
    suspend fun deleteByDownloadId(downloadId: Long)
}
