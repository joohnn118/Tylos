package com.udm.common

import java.util.Locale

sealed interface AppResult<out T> {
    data class Success<T>(val value: T) : AppResult<T>
    data class Failure(val error: AppError) : AppResult<Nothing>
}

data class AppError(
    val errorClass: ErrorClass,
    val code: String,
    val userMessage: String,
    val httpStatus: Int? = null
)

enum class ErrorClass {
    TRANSIENT,
    PERMANENT,
    POLICY,
    AUTH,
    STORAGE,
    VALIDATION
}

enum class DownloadStatus {
    QUEUED,
    ACTIVE,
    PAUSED,
    VERIFYING,
    PUBLISHING,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

enum class RequestedAction(val wakesHost: Boolean) {
    NONE(false),
    PAUSE(false),
    RESUME(true),
    CANCEL(false),
    START(true),
    RETRY(true),
    REVALIDATE(true),
    RESTART(true)
}

enum class PauseReason {
    NONE,
    USER,
    SYSTEM,
    PREEMPTED,
    BATTERY,
    NETWORK,
    QUOTA_EXCEEDED,
    SCHEDULE_WINDOW
}

enum class ExecutionHost {
    NONE,
    FOREGROUND_SERVICE,
    USER_INITIATED_JOB,
    WORKER
}

enum class DownloadPriority(val weight: Int) {
    LOW(0),
    NORMAL(1),
    HIGH(2)
}
enum class ValidatorType(val allowsSegmentation: Boolean) {
    NONE(true),
    LAST_MODIFIED(true),
    WEAK_ETAG(true),
    STRONG_ETAG(true)
}
enum class FileCategory {
    VIDEO,
    AUDIO,
    DOCUMENT,
    ARCHIVE,
    APK,
    IMAGE,
    OTHER
}

enum class DuplicatePolicy {
    SUFFIX,
    OVERWRITE,
    SKIP
}

enum class FinalizationState {
    NONE,
    STAGED,
    PUBLISHING,
    PUBLISHED
}

enum class NetworkType {
    NONE,
    WIFI,
    CELLULAR,
    ETHERNET,
    OTHER
}

enum class SampleGranularity {
    SECOND,
    MINUTE
}

enum class SegmentStatus {
    PENDING,
    ACTIVE,
    DONE,
    FAILED
}

enum class ThemeMode {
    DARK,
    SYSTEM,
    LIGHT
}

enum class LayoutDensity {
    COMPACT,
    STANDARD,
    COMFORTABLE
}

enum class AnimationLevel {
    FULL,
    REDUCED,
    OFF
}

enum class CornerStyle {
    SHARP,
    SOFT,
    ROUND,
    PILL
}

enum class ProgressStyle {
    LIVING_STREAMS,
    CLASSIC_BAR,
    THIN_LINE,
    RING,
    NUMERIC
}

enum class CalendarSystem {
    AUTO,
    GREGORIAN,
    JALALI
}

enum class LogRetentionPolicy(val days: Int?) {
    OFF(0),
    SEVEN_DAYS(7),
    THIRTY_DAYS(30),
    NINETY_DAYS(90),
    FOREVER(null)
}
enum class ScheduleMode {
    AUTO_CONSTRAINED,
    PROMPT_NOTIFICATION
}

enum class EnqueueMode {
    START_NOW,
    ADD_PAUSED,
    SCHEDULE_QUEUE
}

enum class PerLinkProxyMode {
    DEFAULT,
    DIRECT,
    HTTP,
    SOCKS5;

    companion object {
        fun fromRaw(raw: String?): PerLinkProxyMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

/** Natural, locale-independent ordering: part01 -> part02 -> part10, S01E01 -> S01E12. */
object NaturalSort {
    private val tokenPattern = Regex("\\d+|\\D+")

    private data class SortKey(val original: String, val tokens: List<String>)

    private fun key(value: String): SortKey = SortKey(
        original = value,
        tokens = tokenPattern.findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()
    )

    fun <T> sorted(values: List<T>, selector: (T) -> String): List<T> {
        if (values.size <= 1) return values
        val decorated = values.map { it to key(selector(it)) }
        return decorated.sortedWith { left, right -> compareKeys(left.second, right.second) }.map { it.first }
    }

    fun compare(left: String, right: String): Int = compareKeys(key(left), key(right))

    private fun compareKeys(left: SortKey, right: SortKey): Int {
        val a = left.tokens
        val b = right.tokens
        val shared = minOf(a.size, b.size)
        for (i in 0 until shared) {
            val x = a[i]
            val y = b[i]
            val cmp = if (x.first().isDigit() && y.first().isDigit()) {
                val nx = x.trimStart('0').ifEmpty { "0" }
                val ny = y.trimStart('0').ifEmpty { "0" }
                when {
                    nx.length != ny.length -> nx.length.compareTo(ny.length)
                    nx != ny -> nx.compareTo(ny)
                    else -> x.length.compareTo(y.length)
                }
            } else {
                x.compareTo(y)
            }
            if (cmp != 0) return cmp
        }
        val sizeCmp = a.size.compareTo(b.size)
        if (sizeCmp != 0) return sizeCmp
        return left.original.compareTo(right.original, ignoreCase = true)
    }
}

data class TransferNotificationState(
    val activeCount: Int,
    val totalBytesPerSecond: Long,
    val isFinalizing: Boolean = false,
    val items: List<Item>
) {
    data class Item(
        val downloadId: Long,
        val displayName: String,
        val status: DownloadStatus,
        val downloadedBytes: Long,
        val totalBytes: Long?,
        val bytesPerSecond: Long,
        val finalizationState: FinalizationState
    ) {
        val progressFraction: Float
            get() = totalBytes?.takeIf { it > 0 }
                ?.let { (downloadedBytes.toFloat() / it.toFloat()).coerceIn(0f, 1f) }
                ?: 0f

        val isIndeterminate: Boolean
            get() = totalBytes == null || totalBytes <= 0
    }
}
