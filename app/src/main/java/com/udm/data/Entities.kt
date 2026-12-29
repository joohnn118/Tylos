package com.udm.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.udm.common.*

@Entity(
    tableName = "download",
    indices = [
        Index("status"),
        Index("host", "path"),
        Index("normalizedKey"),
        Index("priority", "createdAt"),
        Index("queueOrder")
    ]
)
data class DownloadEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val url: String,
    val finalUrl: String? = null,
    val host: String,
    val path: String,
    val fileName: String,
    val mimeType: String? = null,
    val category: FileCategory = FileCategory.OTHER,

    val status: DownloadStatus = DownloadStatus.QUEUED,
    val requestedAction: RequestedAction = RequestedAction.NONE,
    val pauseReason: PauseReason = PauseReason.NONE,
    val priority: DownloadPriority = DownloadPriority.NORMAL,

    val totalBytes: Long? = null,
    val downloadedBytes: Long = 0,
    val speedLimitBytesPerSec: Long = 0,
    val connectionCount: Int = 0,

    val supportsRange: Boolean = false,
    val validatorType: ValidatorType = ValidatorType.NONE,
    val eTag: String? = null,
    val lastModified: String? = null,
    val normalizedKey: String? = null,

    val allowInsecureHttp: Boolean = false,
    val expectedSha256: String? = null,
    val actualSha256: String? = null,

    val destinationTreeUri: String? = null,
    val finalizationState: FinalizationState = FinalizationState.NONE,
    val publishTargetUri: String? = null,
    val publishTempName: String? = null,

    val retryCount: Int = 0,
    val nextRetryAt: Long? = null,
    val errorCode: String? = null,
    val errorClass: ErrorClass? = null,

    val scheduledAt: Long? = null,
    val scheduleMode: ScheduleMode = ScheduleMode.AUTO_CONSTRAINED,

    val ownerToken: String? = null,
    val ownerHeartbeatAt: Long? = null,
    val executionHost: ExecutionHost = ExecutionHost.NONE,
    val isPrivate: Boolean = false,
    val createdAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val queueOrder: Long = createdAt,
    val manualOverride: Boolean = false,
    val proxyMode: String = "DEFAULT",
    val proxyHost: String? = null,
    val proxyPort: Int = 0,
    val proxyUsername: String? = null,
    val proxyPasswordBlob: String? = null,
    val activeDurationMs: Long = 0L,
    val originPageUrl: String? = null
)
@Entity(
    tableName = "download_segment",
    foreignKeys = [
        ForeignKey(
            entity = DownloadEntity::class,
            parentColumns = ["id"],
            childColumns = ["downloadId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("downloadId"), Index("downloadId", "index", unique = true)]
)
data class DownloadSegmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val downloadId: Long,
    val index: Int,
    val startByte: Long,
    val endByte: Long,
    val currentByte: Long,
    val status: SegmentStatus = SegmentStatus.PENDING
)

@Entity(
    tableName = "request_context",
    foreignKeys = [
        ForeignKey(
            entity = DownloadEntity::class,
            parentColumns = ["id"],
            childColumns = ["downloadId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("downloadId", unique = true)]
)
data class RequestContextEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val downloadId: Long,
    val userAgent: String? = null,
    val referer: String? = null,
    val originHost: String? = null,
    val credentialOrigin: String? = null,
    val encryptedHeaderBlob: ByteArray? = null,
    val headerIv: ByteArray? = null,
    val encryptedCookieBlob: ByteArray? = null,
    val cookieIv: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RequestContextEntity) return false
        return id == other.id &&
                downloadId == other.downloadId &&
                userAgent == other.userAgent &&
                referer == other.referer &&
                originHost == other.originHost &&
                credentialOrigin == other.credentialOrigin &&
                encryptedHeaderBlob.contentEquals(other.encryptedHeaderBlob) &&
                headerIv.contentEquals(other.headerIv) &&
                encryptedCookieBlob.contentEquals(other.encryptedCookieBlob) &&
                cookieIv.contentEquals(other.cookieIv)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + downloadId.hashCode()
        result = 31 * result + (userAgent?.hashCode() ?: 0)
        result = 31 * result + (referer?.hashCode() ?: 0)
        result = 31 * result + (originHost?.hashCode() ?: 0)
        result = 31 * result + (credentialOrigin?.hashCode() ?: 0)
        result = 31 * result + (encryptedHeaderBlob?.contentHashCode() ?: 0)
        result = 31 * result + (headerIv?.contentHashCode() ?: 0)
        result = 31 * result + (encryptedCookieBlob?.contentHashCode() ?: 0)
        result = 31 * result + (cookieIv?.contentHashCode() ?: 0)
        return result
    }
}

@Entity(
    tableName = "speed_sample",
    indices = [
        Index("downloadId"),
        Index("timestamp"),
        Index("granularity"),
        Index("downloadId", "granularity", "timestamp")
    ]
)
data class SpeedSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val downloadId: Long,
    val timestamp: Long,
    val bytesPerSecond: Long,
    val bytesDelta: Long,
    val networkType: NetworkType,
    val granularity: SampleGranularity
)

@Entity(
    tableName = "download_event_log",
    indices = [Index("downloadId"), Index("timestamp")]
)
data class DownloadEventLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val downloadId: Long,
    val timestamp: Long,
    val type: String,
    val httpStatus: Int? = null,
    val errorClass: ErrorClass? = null,
    val message: String? = null
)

@Entity(tableName = "theme_profile")
data class ThemeProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val tokensJson: String,
    val isBuiltIn: Boolean = false,
    val updatedAt: Long
)

@Entity(
    tableName = "browser_bookmark",
    indices = [Index("url", unique = true), Index("createdAt")]
)
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val url: String,
    val faviconUrl: String? = null,
    val createdAt: Long
)

@Entity(
    tableName = "browser_history",
    indices = [Index("visitedAt"), Index("url")]
)
data class BrowserHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val url: String,
    val visitedAt: Long
)

@Entity(
    tableName = "browser_tab",
    indices = [Index("position")]
)
data class BrowserTabEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val position: Int,
    val url: String,
    val title: String?,
    val stateBlob: ByteArray?,
    val updatedAt: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BrowserTabEntity) return false
        return id == other.id &&
                position == other.position &&
                url == other.url &&
                title == other.title &&
                stateBlob.contentEquals(other.stateBlob) &&
                updatedAt == other.updatedAt
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + position
        result = 31 * result + url.hashCode()
        result = 31 * result + (title?.hashCode() ?: 0)
        result = 31 * result + (stateBlob?.contentHashCode() ?: 0)
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}

@Entity(
    tableName = "torrent_task",
    foreignKeys = [
        ForeignKey(
            entity = DownloadEntity::class,
            parentColumns = ["id"],
            childColumns = ["downloadId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("infoHash"),
        Index("torrentPhase")
    ]
)
data class TorrentTaskEntity(
    @PrimaryKey val downloadId: Long,
    val infoHash: String,
    val magnetUri: String? = null,
    val torrentFilePath: String? = null,
    val fastResumePath: String? = null,
    val stagingDirPath: String? = null,
    val torrentPhase: String = "QUEUED",
    val totalTorrentBytes: Long = 0L,
    val selectedBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val downloadRateBytesPerSec: Long = 0L,
    val uploadRateBytesPerSec: Long = 0L,
    val seeders: Int = 0,
    val peers: Int = 0,
    val selectedFilesJson: String = "",
    val fileCount: Int = 0,
    val selectedFileCount: Int = 0,
    val stopSeedingOnComplete: Boolean = true,
    val shareRatioLimit: Float = 1.0f,
    val downloadLimitBytesPerSec: Long = 0L,
    val uploadLimitBytesPerSec: Long = 0L,
    val wifiOnlyOverride: Boolean? = null,
    val sequentialDownload: Boolean = false,
    val isPublished: Boolean = false,
    val updatedAt: Long = 0L
)

