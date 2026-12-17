package com.udm.common

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import com.udm.R
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.text.NumberFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

data class AppDispatchers(
    val io: CoroutineDispatcher,
    val default: CoroutineDispatcher,
    val main: CoroutineDispatcher,
    val transfer: CoroutineDispatcher
)

@Module
@InstallIn(SingletonComponent::class)
object DispatcherModule {
    @Provides
    @Singleton
    fun provideDispatchers(): AppDispatchers = AppDispatchers(
        io = Dispatchers.IO,
        default = Dispatchers.Default,
        main = Dispatchers.Main,
        transfer = Dispatchers.IO
    )
}

object BidiText {
    const val LRI: Char = '\u2066'
    const val RLI: Char = '\u2067'
    const val FSI: Char = '\u2068'
    const val PDI: Char = '\u2069'

    private val CONTROLS = charArrayOf(
        LRI, RLI, FSI, PDI,
        '\u200E', // LRM
        '\u200F', // RLM
        '\u202A', // LRE
        '\u202B', // RLE
        '\u202C', // PDF
        '\u202D', // LRO
        '\u202E'  // RLO
    )

    fun ltr(value: String): String =
        if (value.isEmpty() || isIsolated(value)) value else "$LRI$value$PDI"

    fun rtl(value: String): String =
        if (value.isEmpty() || isIsolated(value)) value else "$RLI$value$PDI"

    fun auto(value: String): String =
        if (value.isEmpty() || isIsolated(value)) value else "$FSI$value$PDI"

    fun strip(value: String): String {
        if (!containsControls(value)) return value
        return value.filterNot { it in CONTROLS }
    }

    fun isIsolated(value: String): Boolean =
        value.length >= 2 &&
                (value[0] == LRI || value[0] == RLI || value[0] == FSI) &&
                value[value.lastIndex] == PDI &&
                balancedToEnd(value)

    fun containsControls(value: String): Boolean = value.any { it in CONTROLS }

    private fun balancedToEnd(value: String): Boolean {
        var depth = 0
        for (i in value.indices) {
            when (value[i]) {
                LRI, RLI, FSI -> depth++
                PDI -> {
                    depth--
                    if (depth == 0 && i != value.lastIndex) return false
                }
            }
        }
        return depth == 0
    }
}

object LatinText {
    private const val PERSIAN_ZERO = '\u06F0' // ۰
    private const val PERSIAN_NINE = '\u06F9' // ۹
    private const val ARABIC_ZERO = '\u0660'  // ٠
    private const val ARABIC_NINE = '\u0669'  // ٩

    fun number(value: Long): String = value.toString()
    fun number(value: Int): String = value.toString()

    fun toAsciiDigits(value: String): String {
        if (value.none { it in PERSIAN_ZERO..PERSIAN_NINE || it in ARABIC_ZERO..ARABIC_NINE }) {
            return value
        }
        return buildString(value.length) {
            for (c in value) {
                append(
                    when (c) {
                        in PERSIAN_ZERO..PERSIAN_NINE -> '0' + (c - PERSIAN_ZERO)
                        in ARABIC_ZERO..ARABIC_NINE -> '0' + (c - ARABIC_ZERO)
                        else -> c
                    }
                )
            }
        }
    }

    fun hasNonAsciiDigits(value: String): Boolean =
        value.any { it in PERSIAN_ZERO..PERSIAN_NINE || it in ARABIC_ZERO..ARABIC_NINE }

    fun isCleanTechnical(value: String): Boolean =
        !hasNonAsciiDigits(value) && !BidiText.containsControls(value)

    fun clean(value: String): String = toAsciiDigits(BidiText.strip(value))

    fun httpStatus(code: Int): String = BidiText.ltr(code.toString())
    fun url(value: String): String = BidiText.ltr(clean(value))
    fun host(value: String): String = BidiText.ltr(clean(value))
    fun mimeType(value: String): String = BidiText.ltr(clean(value))
    fun extension(value: String): String = BidiText.ltr(clean(value.removePrefix(".")))

    fun sha256(hex: String, grouped: Boolean = false): String {
        val clean = clean(hex)
        val body = if (grouped) clean.chunked(8).joinToString(" ") else clean
        return BidiText.ltr(body)
    }
}

object LocaleNumbers {
    private const val PERSIAN_LANGUAGE = "fa"

    fun forFormatting(locale: Locale): Locale {
        if (locale.language != PERSIAN_LANGUAGE) return locale
        if (locale.getUnicodeLocaleType("nu") != null) return locale
        return runCatching {
            Locale.Builder()
                .setLocale(locale)
                .setUnicodeLocaleKeyword("nu", "arabext")
                .build()
        }.getOrDefault(locale)
    }

    fun decimal(locale: Locale, maxFractionDigits: Int, minFractionDigits: Int = 0): NumberFormat =
        NumberFormat.getNumberInstance(forFormatting(locale)).apply {
            this.maximumFractionDigits = maxFractionDigits
            this.minimumFractionDigits = minFractionDigits
            isGroupingUsed = true
        }

    fun integer(locale: Locale): NumberFormat =
        NumberFormat.getIntegerInstance(forFormatting(locale)).apply { isGroupingUsed = true }

    fun percent(locale: Locale): NumberFormat =
        NumberFormat.getPercentInstance(forFormatting(locale)).apply { maximumFractionDigits = 0 }

    fun padded(locale: Locale, value: Int, width: Int): String {
        val nf = NumberFormat.getIntegerInstance(forFormatting(locale)).apply {
            isGroupingUsed = false
            minimumIntegerDigits = width
        }
        return nf.format(value.toLong())
    }
}

object ContextLocale {
    fun of(context: Context): Locale {
        val config = context.resources.configuration
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.locales.get(0) ?: Locale.getDefault()
        } else {
            @Suppress("DEPRECATION")
            config.locale ?: Locale.getDefault()
        }
    }

    fun isPersian(context: Context): Boolean = of(context).language == "fa"
}

object ByteFormat {
    private val UNITS = arrayOf("B", "KB", "MB", "GB", "TB")
    private const val STEP = 1024.0

    fun raw(bytes: Long, locale: Locale = Locale.getDefault()): String {
        if (bytes < 0) return raw(0, locale)
        var value = bytes.toDouble()
        var unitIndex = 0
        while (value >= STEP && unitIndex < UNITS.lastIndex) {
            value /= STEP
            unitIndex++
        }
        val fractionDigits = when {
            unitIndex == 0 -> 0
            value < 10 -> 1
            else -> 0
        }
        val nf = LocaleNumbers.decimal(locale, fractionDigits)
        return "${nf.format(value)} ${UNITS[unitIndex]}"
    }

    fun format(bytes: Long, locale: Locale = Locale.getDefault()): String =
        BidiText.ltr(raw(bytes, locale))

    fun formatProgress(downloaded: Long, total: Long?, locale: Locale = Locale.getDefault()): String =
        if (total == null || total <= 0L) {
            format(downloaded, locale)
        } else {
            BidiText.ltr("${raw(downloaded, locale)} / ${raw(total, locale)}")
        }

    fun formatExact(bytes: Long, locale: Locale = Locale.getDefault()): String =
        BidiText.ltr("${LocaleNumbers.integer(locale).format(abs(bytes))} ${UNITS[0]}")
}

object SpeedFormat {
    fun raw(bytesPerSecond: Long, locale: Locale = Locale.getDefault()): String =
        "${ByteFormat.raw(bytesPerSecond.coerceAtLeast(0L), locale)}/s"

    fun format(bytesPerSecond: Long, locale: Locale = Locale.getDefault()): String =
        BidiText.ltr(raw(bytesPerSecond, locale))

    fun formatOrNull(bytesPerSecond: Long, locale: Locale = Locale.getDefault()): String? =
        if (bytesPerSecond <= 0L) null else format(bytesPerSecond, locale)
}

object PercentFormat {
    fun format(fraction: Float, locale: Locale = Locale.getDefault()): String {
        val clamped = fraction.coerceIn(0f, 1f)
        return BidiText.ltr(LocaleNumbers.percent(locale).format(clamped.toDouble()))
    }

    fun fromBytes(downloaded: Long, total: Long?, locale: Locale = Locale.getDefault()): String? {
        if (total == null || total <= 0L) return null
        return format(downloaded.toFloat() / total.toFloat(), locale)
    }
}

object DurationFormat {
    fun compact(millis: Long, locale: Locale = Locale.getDefault()): String {
        val totalSeconds = (millis.coerceAtLeast(0L) / 1000.0).roundToLong()
        val hours = (totalSeconds / 3600).toInt()
        val minutes = ((totalSeconds % 3600) / 60).toInt()
        val seconds = (totalSeconds % 60).toInt()

        val body = if (hours > 0) {
            "${LocaleNumbers.padded(locale, hours, 1)}:" +
                    "${LocaleNumbers.padded(locale, minutes, 2)}:" +
                    LocaleNumbers.padded(locale, seconds, 2)
        } else {
            "${LocaleNumbers.padded(locale, minutes, 1)}:" +
                    LocaleNumbers.padded(locale, seconds, 2)
        }
        return BidiText.ltr(body)
    }

    fun spoken(context: Context, millis: Long): String {
        val locale = ContextLocale.of(context)
        val totalSeconds = (millis.coerceAtLeast(0L) / 1000.0).roundToLong()
        val hours = (totalSeconds / 3600).toInt()
        val minutes = ((totalSeconds % 3600) / 60).toInt()
        val seconds = (totalSeconds % 60).toInt()
        val nf = LocaleNumbers.integer(locale)

        return when {
            hours > 0 -> context.resources.getQuantityString(
                R.plurals.duration_hours, hours, nf.format(hours.toLong())
            ) + " " + context.resources.getQuantityString(
                R.plurals.duration_minutes, minutes, nf.format(minutes.toLong())
            )
            minutes > 0 -> context.resources.getQuantityString(
                R.plurals.duration_minutes, minutes, nf.format(minutes.toLong())
            )
            else -> context.resources.getQuantityString(
                R.plurals.duration_seconds, seconds, nf.format(seconds.toLong())
            )
        }
    }

    fun etaOrNull(remainingBytes: Long, bytesPerSecond: Long, locale: Locale = Locale.getDefault()): String? {
        if (bytesPerSecond <= 0L || remainingBytes <= 0L) return null
        val millis = ((remainingBytes.toDouble() / bytesPerSecond.toDouble()) * 1000.0).roundToLong()
        return compact(millis, locale)
    }
}

object RelativeTimeFormat {
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    fun format(context: Context, epochMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
        val delta = nowMillis - epochMillis
        if (delta < 0) return context.getString(R.string.relative_time_just_now)

        val locale = ContextLocale.of(context)
        val nf = LocaleNumbers.integer(locale)
        val res = context.resources

        return when {
            delta < MINUTE -> res.getString(R.string.relative_time_just_now)
            delta < HOUR -> {
                val n = (delta / MINUTE).toInt()
                res.getQuantityString(R.plurals.relative_time_minutes_ago, n, nf.format(n.toLong()))
            }
            delta < DAY -> {
                val n = (delta / HOUR).toInt()
                res.getQuantityString(R.plurals.relative_time_hours_ago, n, nf.format(n.toLong()))
            }
            delta < 30 * DAY -> {
                val n = (delta / DAY).toInt()
                res.getQuantityString(R.plurals.relative_time_days_ago, n, nf.format(n.toLong()))
            }
            else -> UdmDateFormatter.date(context, epochMillis)
        }
    }
}

data class JalaliDate(val year: Int, val month: Int, val day: Int) {
    init {
        require(month in 1..12) { "Jalali month out of range: $month" }
        require(day in 1..31) { "Jalali day out of range: $day" }
    }

    fun toGregorian(): GregorianDate = jalaliToGregorian(year, month, day)

    fun dayOfYear(): Int =
        if (month <= 6) (month - 1) * 31 + day else 186 + (month - 7) * 30 + day

    companion object {
        private val GREGORIAN_MONTH_OFFSET =
            intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)

        fun monthLength(year: Int, month: Int): Int = when {
            month <= 6 -> 31
            month <= 11 -> 30
            isLeapYear(year) -> 30
            else -> 29
        }

        fun isLeapYear(year: Int): Boolean {
            val a = year - 474
            val b = a.mod(2820) + 474
            return ((b + 38) * 682).mod(2816) < 682
        }

        fun fromGregorian(gYear: Int, gMonth: Int, gDay: Int): JalaliDate {
            require(gMonth in 1..12) { "Gregorian month out of range: $gMonth" }
            require(gDay in 1..31) { "Gregorian day out of range: $gDay" }

            val gy2 = if (gMonth > 2) gYear + 1 else gYear
            var days = 355_666 +
                    (365 * gYear) +
                    ((gy2 + 3) / 4) -
                    ((gy2 + 99) / 100) +
                    ((gy2 + 399) / 400) +
                    gDay +
                    GREGORIAN_MONTH_OFFSET[gMonth - 1]

            var jYear = -1595 + (33 * (days / 12_053))
            days %= 12_053
            jYear += 4 * (days / 1_461)
            days %= 1_461
            if (days > 365) {
                jYear += (days - 1) / 365
                days = (days - 1) % 365
            }
            return if (days < 186) {
                JalaliDate(jYear, 1 + days / 31, 1 + (days % 31))
            } else {
                JalaliDate(jYear, 7 + (days - 186) / 30, 1 + ((days - 186) % 30))
            }
        }

        fun jalaliToGregorian(jYear: Int, jMonth: Int, jDay: Int): GregorianDate {
            val jy = jYear + 1595
            var days = -355_668 +
                    (365 * jy) +
                    ((jy / 33) * 8) +
                    (((jy % 33) + 3) / 4) +
                    jDay +
                    if (jMonth < 7) (jMonth - 1) * 31 else ((jMonth - 7) * 30) + 186

            var gYear = 400 * (days / 146_097)
            days %= 146_097
            if (days > 36_524) {
                days--
                gYear += 100 * (days / 36_524)
                days %= 36_524
                if (days >= 365) days++
            }
            gYear += 4 * (days / 1_461)
            days %= 1_461
            if (days > 365) {
                gYear += (days - 1) / 365
                days = (days - 1) % 365
            }

            var gDay = days + 1
            val leap = (gYear % 4 == 0 && gYear % 100 != 0) || gYear % 400 == 0
            val monthLengths = intArrayOf(
                31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31
            )
            var gMonth = 0
            while (gMonth < 12 && gDay > monthLengths[gMonth]) {
                gDay -= monthLengths[gMonth]
                gMonth++
            }
            return GregorianDate(gYear, gMonth + 1, gDay)
        }
    }
}

data class GregorianDate(val year: Int, val month: Int, val day: Int)

object UdmDateFormatter {
    fun resolve(system: CalendarSystem, context: Context): CalendarSystem = when (system) {
        CalendarSystem.AUTO ->
            if (ContextLocale.isPersian(context)) CalendarSystem.JALALI else CalendarSystem.GREGORIAN
        else -> system
    }

    fun date(
        context: Context,
        epochMillis: Long,
        system: CalendarSystem = CalendarSystem.AUTO,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val locale = ContextLocale.of(context)
        val cal = calendarAt(epochMillis, timeZone)
        return when (resolve(system, context)) {
            CalendarSystem.JALALI -> {
                val j = JalaliDate.fromGregorian(
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH) + 1,
                    cal.get(Calendar.DAY_OF_MONTH)
                )
                BidiText.ltr(
                    "${LocaleNumbers.padded(locale, j.year, 4)}/" +
                            "${LocaleNumbers.padded(locale, j.month, 2)}/" +
                            LocaleNumbers.padded(locale, j.day, 2)
                )
            }
            else -> BidiText.ltr(
                "${LocaleNumbers.padded(locale, cal.get(Calendar.YEAR), 4)}-" +
                        "${LocaleNumbers.padded(locale, cal.get(Calendar.MONTH) + 1, 2)}-" +
                        LocaleNumbers.padded(locale, cal.get(Calendar.DAY_OF_MONTH), 2)
            )
        }
    }

    fun longDate(
        context: Context,
        epochMillis: Long,
        system: CalendarSystem = CalendarSystem.AUTO,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val locale = ContextLocale.of(context)
        val cal = calendarAt(epochMillis, timeZone)
        val resolved = resolve(system, context)

        return if (resolved == CalendarSystem.JALALI) {
            val j = JalaliDate.fromGregorian(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
            val names = context.resources.getStringArray(R.array.jalali_month_names)
            context.getString(
                R.string.date_long_pattern,
                BidiText.ltr(LocaleNumbers.padded(locale, j.day, 1)),
                names[j.month - 1],
                BidiText.ltr(LocaleNumbers.padded(locale, j.year, 4))
            )
        } else {
            val names = context.resources.getStringArray(R.array.gregorian_month_names)
            context.getString(
                R.string.date_long_pattern,
                BidiText.ltr(LocaleNumbers.padded(locale, cal.get(Calendar.DAY_OF_MONTH), 1)),
                names[cal.get(Calendar.MONTH)],
                BidiText.ltr(LocaleNumbers.padded(locale, cal.get(Calendar.YEAR), 4))
            )
        }
    }

    fun time(
        context: Context,
        epochMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val locale = ContextLocale.of(context)
        val cal = calendarAt(epochMillis, timeZone)
        return BidiText.ltr(
            "${LocaleNumbers.padded(locale, cal.get(Calendar.HOUR_OF_DAY), 2)}:" +
                    LocaleNumbers.padded(locale, cal.get(Calendar.MINUTE), 2)
        )
    }

    fun dateTime(
        context: Context,
        epochMillis: Long,
        system: CalendarSystem = CalendarSystem.AUTO,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String = context.getString(
        R.string.date_time_pattern,
        date(context, epochMillis, system, timeZone),
        time(context, epochMillis, timeZone)
    )

    private fun calendarAt(epochMillis: Long, timeZone: TimeZone): Calendar =
        Calendar.getInstance(timeZone, Locale.ROOT).apply { timeInMillis = epochMillis }
}

object TechnicalClipboard {
    enum class Kind { URL, HASH, PATH, HOST, MIME, OTHER }

    @Volatile
    private var lastCopied: String? = null

    fun copyTechnical(context: Context, label: String, rawValue: String, kind: Kind = Kind.OTHER): String {
        val clean = LatinText.clean(rawValue)
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText(label, clean))
        lastCopied = clean
        return clean
    }

    fun copyHumanText(context: Context, label: String, value: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText(label, value))
        lastCopied = value
    }

    fun lastCopied(): String? = lastCopied

    fun lastCopiedWasClean(): Boolean = lastCopied?.let { LatinText.isCleanTechnical(it) } ?: true
}

object ShareTextBuilder {
    fun technicalOnly(rawValue: String): String = LatinText.clean(rawValue)

    fun sentence(context: Context, fileName: String, url: String, sizeBytes: Long?): String {
        val locale = ContextLocale.of(context)
        val isolatedName = BidiText.auto(BidiText.strip(fileName))
        val isolatedUrl = LatinText.url(url)
        return if (sizeBytes != null && sizeBytes > 0L) {
            context.getString(
                R.string.share_sentence_with_size,
                isolatedName,
                ByteFormat.format(sizeBytes, locale),
                isolatedUrl
            )
        } else {
            context.getString(R.string.share_sentence, isolatedName, isolatedUrl)
        }
    }
}

object TimeFormat {
    fun etaMillis(remainingBytes: Long, bytesPerSecond: Long): Long? {
        if (bytesPerSecond <= 0L) return null
        if (remainingBytes <= 0L) return 0L
        return max(0L, ((remainingBytes.toDouble() / bytesPerSecond.toDouble()) * 1000.0).roundToLong())
    }

    fun formatDuration(millis: Long, locale: Locale = Locale.getDefault()): String =
        DurationFormat.compact(millis, locale)
}

object DateFormatUtil {
    fun formatEpoch(
        epochMillis: Long,
        calendarSystem: CalendarSystem,
        locale: Locale = Locale.getDefault()
    ): String {
        val cal = Calendar.getInstance().apply { timeInMillis = epochMillis }
        val resolved = when (calendarSystem) {
            CalendarSystem.AUTO -> if (locale.language == "fa") CalendarSystem.JALALI else CalendarSystem.GREGORIAN
            else -> calendarSystem
        }
        val timeStr = "${LocaleNumbers.padded(locale, cal.get(Calendar.HOUR_OF_DAY), 2)}:" +
                LocaleNumbers.padded(locale, cal.get(Calendar.MINUTE), 2)
        val dateStr = if (resolved == CalendarSystem.JALALI) {
            val j = JalaliDate.fromGregorian(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
            "${LocaleNumbers.padded(locale, j.year, 4)}/" +
                    "${LocaleNumbers.padded(locale, j.month, 2)}/" +
                    LocaleNumbers.padded(locale, j.day, 2)
        } else {
            "${LocaleNumbers.padded(locale, cal.get(Calendar.YEAR), 4)}-" +
                    "${LocaleNumbers.padded(locale, cal.get(Calendar.MONTH) + 1, 2)}-" +
                    LocaleNumbers.padded(locale, cal.get(Calendar.DAY_OF_MONTH), 2)
        }
        return BidiText.ltr("$dateStr $timeStr")
    }
}

object TechnicalText {
    fun httpStatus(code: Int): String = LatinText.httpStatus(code)
    fun url(value: String): String = LatinText.url(value)
    fun fileName(value: String): String = BidiText.auto(value)
    fun forClipboard(value: String): String = LatinText.clean(value)
}

object RedactingLogger {
    private val sensitiveParams = setOf(
        "token", "sig", "signature", "auth", "authorization",
        "key", "apikey", "api_key", "expires", "x-amz-signature",
        "x-amz-credential", "x-amz-security-token"
    )

    fun redactUrl(value: String): String {
        val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return "<url>"
        val scheme = uri.scheme ?: "url"
        val host = uri.host ?: "<host>"
        return "$scheme://$host/<redacted>"
    }

    fun stripSensitiveParams(value: String): String {
        val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return "<url>"
        if (!uri.isHierarchical) return redactUrl(value)
        return runCatching {
            val builder = uri.buildUpon().clearQuery()
            uri.queryParameterNames.sorted().forEach { name ->
                val encoded = if (name.lowercase() in sensitiveParams) "<redacted>"
                else uri.getQueryParameter(name).orEmpty()
                builder.appendQueryParameter(name, encoded)
            }
            builder.build().toString()
        }.getOrElse { redactUrl(value) }
    }

    fun redactHeaders(headers: Map<String, String>): Map<String, String> =
        headers.mapValues { (key, value) ->
            when (key.lowercase()) {
                "authorization", "cookie", "set-cookie", "x-api-key" -> "<redacted>"
                else -> value
            }
        }

    fun d(tag: String, message: String) { Log.d(tag, message) }
    fun w(tag: String, message: String) { Log.w(tag, message) }
    fun e(tag: String, message: String) { Log.e(tag, message) }
}
