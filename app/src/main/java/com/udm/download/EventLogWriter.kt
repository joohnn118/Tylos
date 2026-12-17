package com.udm.download

import com.udm.common.ErrorClass
import com.udm.common.LogRetentionPolicy
import com.udm.common.RedactingLogger
import com.udm.data.AnalyticsDao
import com.udm.data.DownloadEventLogEntity
import com.udm.data.SettingsDataStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class EventLogWriter @Inject constructor(
    private val analyticsDao: AnalyticsDao,
    private val settings: SettingsDataStore
) {
    enum class EventType {
        STARTED,
        PAUSED,
        RESUMED,
        COMPLETED,
        FAILED,
        CANCELLED,
        RETRIED,
        REVALIDATED,
        RESTARTED,
        VERIFIED_OK,
        VERIFIED_FAIL,
        QUOTA_DEFERRED,
        HOST_TIMEOUT
    }

    suspend fun log(
        downloadId: Long,
        event: EventType,
        statusCode: Int? = null,
        errorClass: ErrorClass? = null,
        hostPath: String? = null
    ) {
        if (settings.settings.first().logRetentionPolicy == LogRetentionPolicy.OFF) return

        // F33 guard: refuse anything containing query params, tokens, or credentials.
        if (hostPath != null && (hostPath.contains('?') || hostPath.contains('=') || hostPath.contains('#'))) {
            RedactingLogger.w(TAG, "EventLogWriter refused hostPath containing query/token chars")
            return
        }

        val cleanHost = hostPath?.takeIf { it.isNotBlank() }?.let { "host=$it" }

        analyticsDao.insertEvent(
            DownloadEventLogEntity(
                downloadId = downloadId,
                timestamp = System.currentTimeMillis(),
                type = event.name,
                httpStatus = statusCode,
                errorClass = errorClass,
                message = cleanHost
            )
        )
    }

    private companion object {
        const val TAG = "EventLogWriter"
    }
}
