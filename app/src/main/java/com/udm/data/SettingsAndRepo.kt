package com.udm.data

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.udm.common.*
import com.udm.download.ActiveTransferRegistry
import com.udm.download.MetadataProbeQueue
import com.udm.download.TransferHostLauncherImpl
import com.udm.download.TransientCredentialStore
import com.udm.storage.SmartAutoRenamer
import com.udm.storage.StagingManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

private val Context.settingsDataStore by preferencesDataStore("tylos_settings")

data class AppSettings(
    val wifiOnlyEnabled: Boolean = false,
    val maxConcurrentDownloads: Int = 3,
    val defaultConnectionsPerDownload: Int = 0,
    val globalSpeedLimitBytesPerSec: Long = 0L,
    val retryMaxAttempts: Int = 5,
    val retryBackoffBaseSeconds: Int = 15,
    val duplicateFilePolicy: DuplicatePolicy = DuplicatePolicy.SUFFIX,
    val allowInsecureHttp: Boolean = false,
    val nativeProxyMode: String = "OFF",
    val nativeProxyHost: String = "",
    val nativeProxyPort: Int = 0,
    val nativeProxyUsername: String = "",
    val nativeProxySecretBlob: String? = null,
    val nativeProxyApplyToBrowser: Boolean = true,
    val siteProfilesJson: String = "[]",
    val pauseBelowBatteryPercent: Int = 15,
    val defaultDestinationTreeUri: String? = null,
    val safOnboardingDone: Boolean = false,
    val languageTag: String = "en",
    val calendarSystem: CalendarSystem = CalendarSystem.AUTO,
    val clipboardMonitorEnabled: Boolean = false,
    val activeThemeId: String = "default_light",
    val themeMode: ThemeMode = ThemeMode.LIGHT,
    val usePersianFont: Boolean = true,
    val fontScale: Float = 1.0f,
    val layoutDensity: LayoutDensity = LayoutDensity.STANDARD,
    val animationLevel: AnimationLevel = AnimationLevel.FULL,
    val cornerStyle: CornerStyle = CornerStyle.ROUND,
    val progressStyle: ProgressStyle = ProgressStyle.CLASSIC_BAR,
    val logRetentionPolicy: LogRetentionPolicy = LogRetentionPolicy.THIRTY_DAYS,
    val browserHistoryRetentionDays: Int = 30,
    val advisoryDataSyncMillisToday: Long = 0L,
    val advisoryDataSyncWindowStart: Long = 0L,
    val quietHoursEnabled: Boolean = false,
    val quietHoursStartHour: Int = 23,
    val quietHoursEndHour: Int = 7,
    val scheduleMode: ScheduleMode = ScheduleMode.AUTO_CONSTRAINED,
    val exportIncludeFullUrls: Boolean = false,
    val defaultSearchEngine: String = "GOOGLE",
    val autoRenameEnabled: Boolean = false,
    val autoRenameExtractUrlParams: Boolean = true,
    val autoRenamePattern: String = SmartAutoRenamer.DEFAULT_PATTERN,
    val autoRenameCounter: Int = 1,
    val folderRoutingEnabled: Boolean = false,
    val wifiCapEnabled: Boolean = false,
    val wifiCapBytes: Long = DEFAULT_WIFI_CAP_BYTES,
    val wifiUsedBytes: Long = 0L,
    val cellularCapEnabled: Boolean = false,
    val cellularCapBytes: Long = DEFAULT_CELLULAR_CAP_BYTES,
    val cellularUsedBytes: Long = 0L,
    val smartScheduleEnabled: Boolean = false,
    val smartScheduleStartHour: Int = 2,
    val smartScheduleStartMinute: Int = 0,
    val smartScheduleEndHour: Int = 7,
    val smartScheduleEndMinute: Int = 0,
    val smartScheduleStopAfterQueue: Boolean = true,
    val floatingSpeedWindowEnabled: Boolean = false,
    val floatingSpeedOnlyWhenActive: Boolean = true,
    val floatingSpeedX: Int = -1,
    val floatingSpeedY: Int = -1,
    // Tylos Browser 2.0 Settings
    val browserBarPosition: String = "TOP",
    val browserAdBlockLevel: String = "STANDARD",
    val browserBlockPopups: Boolean = true,
    val browserForceDarkWeb: Boolean = false,
    val browserForceHttps: Boolean = false,
    val browserJavaScriptEnabled: Boolean = true,
    val browserDesktopDefault: Boolean = false,
    val browserShieldAllowlist: Set<String> = emptySet(),
    val browserStartBgMode: String = "GRADIENT",
    val browserStartGradientId: String = "OCEANIC",
    val browserStartCustomColorHex: String = "",
    val browserStartCustomColorBottomHex: String = "",
    val browserStartWallpaperPath: String? = null,
    val browserStartWallpaperDim: Float = 0.35f,
    val browserStartWallpaperBlur: Float = 0f,
    val browserStartShowBrand: Boolean = true,
    val browserStartShowSearch: Boolean = true,
    val browserStartShowSpeedDial: Boolean = true,
    val browserStartShowLiveTransfers: Boolean = true,
    val browserSpeedDialJson: String = "",
    val browserTotalBlockedTrackers: Long = 0L,
    val browserTextZoomPercent: Int = 100,
    val browserMediaNotificationEnabled: Boolean = true,
    // Torrent & Magnet Engine Settings
    val torrentStopSeedingOnComplete: Boolean = true,
    val torrentShareRatioLimit: Float = 1.0f,
    val torrentDownloadSpeedLimitBytesPerSec: Long = 0L,
    val torrentUploadSpeedLimitBytesPerSec: Long = 0L,
    val torrentEncryptionMode: String = "PREFER",
    val torrentWifiOnly: Boolean = false,
    val torrentMaxConnections: Int = 100,
    val torrentSequentialDownloadDefault: Boolean = false,
    val autoCloseOnComplete: Boolean = false,
    val completionSoundEnabled: Boolean = false,
    val completionVibrateEnabled: Boolean = false,
    val analyticsResetAtMs: Long = 0L,
    val groupRelatedDownloads: Boolean = false,
    val lastUpdateCheckAtMs: Long = 0L,
    val dismissedUpdateVersion: String = "",
    val pendingUpdateVersion: String = ""
) {
    companion object {
        const val DEFAULT_WIFI_CAP_BYTES = 5L * 1024L * 1024L * 1024L
        const val DEFAULT_CELLULAR_CAP_BYTES = 1L * 1024L * 1024L * 1024L
    }
}
@Singleton
class SettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private object Keys {
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val MAX_CONCURRENT = intPreferencesKey("max_concurrent")
        val DEFAULT_CONNECTIONS = intPreferencesKey("default_connections")
        val SPEED_LIMIT = longPreferencesKey("speed_limit")
        val RETRY_MAX = intPreferencesKey("retry_max")
        val RETRY_BASE = intPreferencesKey("retry_base")
        val DUPLICATE_POLICY = stringPreferencesKey("duplicate_policy")
        val ALLOW_HTTP = booleanPreferencesKey("allow_http")
        val NATIVE_PROXY_MODE = stringPreferencesKey("native_proxy_mode")
        val NATIVE_PROXY_HOST = stringPreferencesKey("native_proxy_host")
        val NATIVE_PROXY_PORT = intPreferencesKey("native_proxy_port")
        val NATIVE_PROXY_USERNAME = stringPreferencesKey("native_proxy_username")
        val NATIVE_PROXY_SECRET = stringPreferencesKey("native_proxy_secret_cipher")
        val NATIVE_PROXY_APPLY_BROWSER = booleanPreferencesKey("native_proxy_apply_browser")
        val SITE_PROFILES_JSON = stringPreferencesKey("site_profiles_json")
        val PAUSE_BATTERY = intPreferencesKey("pause_battery")
        val DESTINATION_TREE = stringPreferencesKey("destination_tree")
        val SAF_ONBOARDING_DONE = booleanPreferencesKey("saf_onboarding_done")
        val LANGUAGE = stringPreferencesKey("language")
        val CALENDAR = stringPreferencesKey("calendar")
        val CLIPBOARD_MONITOR = booleanPreferencesKey("clipboard_monitor")
        val ACTIVE_THEME_ID = stringPreferencesKey("active_theme_id")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val USE_PERSIAN_FONT = booleanPreferencesKey("use_persian_font")
        val FONT_SCALE = floatPreferencesKey("font_scale")
        val LAYOUT_DENSITY = stringPreferencesKey("layout_density")
        val ANIMATION_LEVEL = stringPreferencesKey("animation_level")
        val CORNER_STYLE = stringPreferencesKey("corner_style")
        val PROGRESS_STYLE = stringPreferencesKey("progress_style")
        val LOG_RETENTION = stringPreferencesKey("log_retention")
        val HISTORY_RETENTION = intPreferencesKey("history_retention")
        val DATASYNC_MILLIS = longPreferencesKey("datasync_millis")
        val DATASYNC_WINDOW = longPreferencesKey("datasync_window")
        val QUIET_ENABLED = booleanPreferencesKey("quiet_enabled")
        val QUIET_START = intPreferencesKey("quiet_start")
        val QUIET_END = intPreferencesKey("quiet_end")
        val SCHEDULE_MODE = stringPreferencesKey("schedule_mode")
        val EXPORT_INCLUDE_FULL_URLS = booleanPreferencesKey("export_include_full_urls")
        val DEFAULT_SEARCH_ENGINE = stringPreferencesKey("default_search_engine")
        val AUTO_RENAME_ENABLED = booleanPreferencesKey("auto_rename_enabled")
        val AUTO_RENAME_EXTRACT_URL_PARAMS = booleanPreferencesKey("auto_rename_extract_url_params")
        val AUTO_RENAME_PATTERN = stringPreferencesKey("auto_rename_pattern")
        val AUTO_RENAME_COUNTER = intPreferencesKey("auto_rename_counter")
        val FOLDER_ROUTING_ENABLED = booleanPreferencesKey("folder_routing_enabled")
        val WIFI_CAP_ENABLED = booleanPreferencesKey("wifi_cap_enabled")
        val WIFI_CAP_BYTES = longPreferencesKey("wifi_cap_bytes")
        val WIFI_USED_BYTES = longPreferencesKey("wifi_used_bytes")
        val CELLULAR_CAP_ENABLED = booleanPreferencesKey("cellular_cap_enabled")
        val CELLULAR_CAP_BYTES = longPreferencesKey("cellular_cap_bytes")
        val CELLULAR_USED_BYTES = longPreferencesKey("cellular_used_bytes")
        val SMART_SCHEDULE_ENABLED = booleanPreferencesKey("smart_schedule_enabled")
        val SMART_SCHEDULE_START_HOUR = intPreferencesKey("smart_schedule_start_hour")
        val SMART_SCHEDULE_START_MINUTE = intPreferencesKey("smart_schedule_start_minute")
        val SMART_SCHEDULE_END_HOUR = intPreferencesKey("smart_schedule_end_hour")
        val SMART_SCHEDULE_END_MINUTE = intPreferencesKey("smart_schedule_end_minute")
        val SMART_SCHEDULE_STOP_AFTER_QUEUE = booleanPreferencesKey("smart_schedule_stop_after_queue")
        val FLOATING_SPEED_ENABLED = booleanPreferencesKey("floating_speed_enabled")
        val FLOATING_SPEED_ONLY_ACTIVE = booleanPreferencesKey("floating_speed_only_active")
        val FLOATING_SPEED_X = intPreferencesKey("floating_speed_x")
        val FLOATING_SPEED_Y = intPreferencesKey("floating_speed_y")
        // Tylos Browser 2.0
        val BROWSER_BAR_POSITION = stringPreferencesKey("browser_bar_position")
        val BROWSER_ADBLOCK_LEVEL = stringPreferencesKey("browser_adblock_level")
        val BROWSER_BLOCK_POPUPS = booleanPreferencesKey("browser_block_popups")
        val BROWSER_FORCE_DARK_WEB = booleanPreferencesKey("browser_force_dark_web")
        val BROWSER_FORCE_HTTPS = booleanPreferencesKey("browser_force_https")
        val BROWSER_JS_ENABLED = booleanPreferencesKey("browser_js_enabled")
        val BROWSER_DESKTOP_DEFAULT = booleanPreferencesKey("browser_desktop_default")
        val BROWSER_SHIELD_ALLOWLIST = stringSetPreferencesKey("browser_shield_allowlist")
        // Tylos Browser 2.0 - Start Page & Speed Dial
        val BROWSER_START_BG_MODE = stringPreferencesKey("browser_start_bg_mode")
        val BROWSER_START_GRADIENT_ID = stringPreferencesKey("browser_start_gradient_id")
        val BROWSER_START_CUSTOM_COLOR_HEX = stringPreferencesKey("browser_start_custom_color_hex")
        val BROWSER_START_CUSTOM_COLOR_BOTTOM_HEX = stringPreferencesKey("browser_start_custom_color_bottom_hex")
        val BROWSER_START_WALLPAPER_PATH = stringPreferencesKey("browser_start_wallpaper_path")
        val BROWSER_START_WALLPAPER_DIM = floatPreferencesKey("browser_start_wallpaper_dim")
        val BROWSER_START_WALLPAPER_BLUR = floatPreferencesKey("browser_start_wallpaper_blur")
        val BROWSER_START_SHOW_BRAND = booleanPreferencesKey("browser_start_show_brand")
        val BROWSER_START_SHOW_SEARCH = booleanPreferencesKey("browser_start_show_search")
        val BROWSER_START_SHOW_SPEED_DIAL = booleanPreferencesKey("browser_start_show_speed_dial")
        val BROWSER_START_SHOW_LIVE_TRANSFERS = booleanPreferencesKey("browser_start_show_live_transfers")
        val BROWSER_SPEED_DIAL_JSON = stringPreferencesKey("browser_speed_dial_json")
        val BROWSER_TOTAL_BLOCKED_TRACKERS = longPreferencesKey("browser_total_blocked_trackers")
        val BROWSER_TEXT_ZOOM_PERCENT = intPreferencesKey("browser_text_zoom_percent")
        val BROWSER_MEDIA_NOTIF_ENABLED = booleanPreferencesKey("browser_media_notif_enabled")
        // Torrent & Magnet Engine
        val TORRENT_STOP_SEEDING_ON_COMPLETE = booleanPreferencesKey("torrent_stop_seeding_on_complete")
        val TORRENT_SHARE_RATIO_LIMIT = floatPreferencesKey("torrent_share_ratio_limit")
        val TORRENT_DOWNLOAD_SPEED_LIMIT = longPreferencesKey("torrent_download_speed_limit")
        val TORRENT_UPLOAD_SPEED_LIMIT = longPreferencesKey("torrent_upload_speed_limit")
        val TORRENT_ENCRYPTION_MODE = stringPreferencesKey("torrent_encryption_mode")
        val TORRENT_WIFI_ONLY = booleanPreferencesKey("torrent_wifi_only")
        val TORRENT_MAX_CONNECTIONS = intPreferencesKey("torrent_max_connections")
        val TORRENT_SEQUENTIAL_DEFAULT = booleanPreferencesKey("torrent_sequential_default")
        val AUTO_CLOSE_ON_COMPLETE = booleanPreferencesKey("auto_close_on_complete")
        val COMPLETION_SOUND_ENABLED = booleanPreferencesKey("completion_sound_enabled")
        val COMPLETION_VIBRATE_ENABLED = booleanPreferencesKey("completion_vibrate_enabled")
        val ANALYTICS_RESET_AT = longPreferencesKey("analytics_reset_at")
        val GROUP_RELATED_DOWNLOADS = booleanPreferencesKey("group_related_downloads")
        val LAST_UPDATE_CHECK_AT = longPreferencesKey("last_update_check_at")
        val DISMISSED_UPDATE_VERSION = stringPreferencesKey("dismissed_update_version")
        val PENDING_UPDATE_VERSION = stringPreferencesKey("pending_update_version")
    }
    data class FgsQuota(val windowStart: Long, val runtimeMs24h: Long)

    val fgsQuota: Flow<FgsQuota> = context.settingsDataStore.data.map { p ->
        FgsQuota(p[Keys.DATASYNC_WINDOW] ?: 0L, p[Keys.DATASYNC_MILLIS] ?: 0L)
    }

    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { p ->
        AppSettings(
            wifiOnlyEnabled = p[Keys.WIFI_ONLY] ?: false,
            maxConcurrentDownloads = p[Keys.MAX_CONCURRENT] ?: 3,
            defaultConnectionsPerDownload = p[Keys.DEFAULT_CONNECTIONS] ?: 0,
            globalSpeedLimitBytesPerSec = p[Keys.SPEED_LIMIT] ?: 0L,
            retryMaxAttempts = p[Keys.RETRY_MAX] ?: 5,
            retryBackoffBaseSeconds = p[Keys.RETRY_BASE] ?: 15,
            duplicateFilePolicy = p[Keys.DUPLICATE_POLICY]?.let { runCatching { DuplicatePolicy.valueOf(it) }.getOrNull() } ?: DuplicatePolicy.SUFFIX,
            allowInsecureHttp = p[Keys.ALLOW_HTTP] ?: false,
            nativeProxyMode = p[Keys.NATIVE_PROXY_MODE] ?: "OFF",
            nativeProxyHost = p[Keys.NATIVE_PROXY_HOST] ?: "",
            nativeProxyPort = p[Keys.NATIVE_PROXY_PORT] ?: 0,
            nativeProxyUsername = p[Keys.NATIVE_PROXY_USERNAME] ?: "",
            nativeProxySecretBlob = p[Keys.NATIVE_PROXY_SECRET],
            nativeProxyApplyToBrowser = p[Keys.NATIVE_PROXY_APPLY_BROWSER] ?: true,
            siteProfilesJson = p[Keys.SITE_PROFILES_JSON] ?: "[]",
            pauseBelowBatteryPercent = p[Keys.PAUSE_BATTERY] ?: 15,
            defaultDestinationTreeUri = p[Keys.DESTINATION_TREE],
            safOnboardingDone = p[Keys.SAF_ONBOARDING_DONE] ?: false,
            languageTag = p[Keys.LANGUAGE] ?: "en",
            calendarSystem = p[Keys.CALENDAR]?.let { runCatching { CalendarSystem.valueOf(it) }.getOrDefault(CalendarSystem.AUTO) } ?: CalendarSystem.AUTO,
            clipboardMonitorEnabled = p[Keys.CLIPBOARD_MONITOR] ?: false,
            activeThemeId = p[Keys.ACTIVE_THEME_ID] ?: "default_light",
            themeMode = p[Keys.THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.LIGHT,
            usePersianFont = p[Keys.USE_PERSIAN_FONT] ?: true,
            fontScale = p[Keys.FONT_SCALE] ?: 1.0f,
            layoutDensity = p[Keys.LAYOUT_DENSITY]?.let { runCatching { LayoutDensity.valueOf(it) }.getOrNull() } ?: LayoutDensity.STANDARD,
            animationLevel = p[Keys.ANIMATION_LEVEL]?.let { runCatching { AnimationLevel.valueOf(it) }.getOrNull() } ?: AnimationLevel.FULL,
            cornerStyle = p[Keys.CORNER_STYLE]?.let { runCatching { CornerStyle.valueOf(it) }.getOrNull() } ?: CornerStyle.ROUND,
            progressStyle = p[Keys.PROGRESS_STYLE]?.let { runCatching { ProgressStyle.valueOf(it) }.getOrNull() } ?: ProgressStyle.CLASSIC_BAR,
            logRetentionPolicy = p[Keys.LOG_RETENTION]?.let { runCatching { LogRetentionPolicy.valueOf(it) }.getOrNull() } ?: LogRetentionPolicy.THIRTY_DAYS,
            browserHistoryRetentionDays = p[Keys.HISTORY_RETENTION] ?: 30,
            advisoryDataSyncMillisToday = p[Keys.DATASYNC_MILLIS] ?: 0L,
            advisoryDataSyncWindowStart = p[Keys.DATASYNC_WINDOW] ?: 0L,
            quietHoursEnabled = p[Keys.QUIET_ENABLED] ?: false,
            quietHoursStartHour = p[Keys.QUIET_START] ?: 23,
            quietHoursEndHour = p[Keys.QUIET_END] ?: 7,
            scheduleMode = p[Keys.SCHEDULE_MODE]?.let { runCatching { ScheduleMode.valueOf(it) }.getOrNull() } ?: ScheduleMode.AUTO_CONSTRAINED,
            exportIncludeFullUrls = p[Keys.EXPORT_INCLUDE_FULL_URLS] ?: false,
            defaultSearchEngine = p[Keys.DEFAULT_SEARCH_ENGINE] ?: "GOOGLE",
            autoRenameEnabled = p[Keys.AUTO_RENAME_ENABLED] ?: false,
            autoRenameExtractUrlParams = p[Keys.AUTO_RENAME_EXTRACT_URL_PARAMS] ?: true,
            autoRenamePattern = p[Keys.AUTO_RENAME_PATTERN]?.takeIf { it.isNotBlank() } ?: SmartAutoRenamer.DEFAULT_PATTERN,
            autoRenameCounter = (p[Keys.AUTO_RENAME_COUNTER] ?: 1).coerceAtLeast(1),
            folderRoutingEnabled = p[Keys.FOLDER_ROUTING_ENABLED] ?: false,
            wifiCapEnabled = p[Keys.WIFI_CAP_ENABLED] ?: false,
            wifiCapBytes = (p[Keys.WIFI_CAP_BYTES] ?: AppSettings.DEFAULT_WIFI_CAP_BYTES).coerceAtLeast(0L),
            wifiUsedBytes = (p[Keys.WIFI_USED_BYTES] ?: 0L).coerceAtLeast(0L),
            cellularCapEnabled = p[Keys.CELLULAR_CAP_ENABLED] ?: false,
            cellularCapBytes = (p[Keys.CELLULAR_CAP_BYTES] ?: AppSettings.DEFAULT_CELLULAR_CAP_BYTES).coerceAtLeast(0L),
            cellularUsedBytes = (p[Keys.CELLULAR_USED_BYTES] ?: 0L).coerceAtLeast(0L),
            smartScheduleEnabled = p[Keys.SMART_SCHEDULE_ENABLED] ?: false,
            smartScheduleStartHour = (p[Keys.SMART_SCHEDULE_START_HOUR] ?: 2).coerceIn(0, 23),
            smartScheduleStartMinute = (p[Keys.SMART_SCHEDULE_START_MINUTE] ?: 0).coerceIn(0, 59),
            smartScheduleEndHour = (p[Keys.SMART_SCHEDULE_END_HOUR] ?: 7).coerceIn(0, 23),
            smartScheduleEndMinute = (p[Keys.SMART_SCHEDULE_END_MINUTE] ?: 0).coerceIn(0, 59),
            smartScheduleStopAfterQueue = p[Keys.SMART_SCHEDULE_STOP_AFTER_QUEUE] ?: true,
            floatingSpeedWindowEnabled = p[Keys.FLOATING_SPEED_ENABLED] ?: false,
            floatingSpeedOnlyWhenActive = p[Keys.FLOATING_SPEED_ONLY_ACTIVE] ?: true,
            floatingSpeedX = p[Keys.FLOATING_SPEED_X] ?: -1,
            floatingSpeedY = p[Keys.FLOATING_SPEED_Y] ?: -1,
            browserBarPosition = p[Keys.BROWSER_BAR_POSITION] ?: "TOP",
            browserAdBlockLevel = p[Keys.BROWSER_ADBLOCK_LEVEL] ?: "STANDARD",
            browserBlockPopups = p[Keys.BROWSER_BLOCK_POPUPS] ?: true,
            browserForceDarkWeb = p[Keys.BROWSER_FORCE_DARK_WEB] ?: false,
            browserForceHttps = p[Keys.BROWSER_FORCE_HTTPS] ?: false,
            browserJavaScriptEnabled = p[Keys.BROWSER_JS_ENABLED] ?: true,
            browserDesktopDefault = p[Keys.BROWSER_DESKTOP_DEFAULT] ?: false,
            browserShieldAllowlist = p[Keys.BROWSER_SHIELD_ALLOWLIST] ?: emptySet(),
            browserStartBgMode = p[Keys.BROWSER_START_BG_MODE] ?: "GRADIENT",
            browserStartGradientId = p[Keys.BROWSER_START_GRADIENT_ID] ?: "OCEANIC",
            browserStartCustomColorHex = p[Keys.BROWSER_START_CUSTOM_COLOR_HEX] ?: "",
            browserStartCustomColorBottomHex = p[Keys.BROWSER_START_CUSTOM_COLOR_BOTTOM_HEX] ?: "",
            browserStartWallpaperPath = p[Keys.BROWSER_START_WALLPAPER_PATH],
            browserStartWallpaperDim = (p[Keys.BROWSER_START_WALLPAPER_DIM] ?: 0.35f).coerceIn(0f, 0.85f),
            browserStartWallpaperBlur = (p[Keys.BROWSER_START_WALLPAPER_BLUR] ?: 0f).coerceIn(0f, 24f),
            browserStartShowBrand = p[Keys.BROWSER_START_SHOW_BRAND] ?: true,
            browserStartShowSearch = p[Keys.BROWSER_START_SHOW_SEARCH] ?: true,
            browserStartShowSpeedDial = p[Keys.BROWSER_START_SHOW_SPEED_DIAL] ?: true,
            browserStartShowLiveTransfers = p[Keys.BROWSER_START_SHOW_LIVE_TRANSFERS] ?: true,
            browserSpeedDialJson = p[Keys.BROWSER_SPEED_DIAL_JSON] ?: "",
            browserTotalBlockedTrackers = (p[Keys.BROWSER_TOTAL_BLOCKED_TRACKERS] ?: 0L).coerceAtLeast(0L),
            browserTextZoomPercent = (p[Keys.BROWSER_TEXT_ZOOM_PERCENT] ?: 100).coerceIn(85, 150),
            browserMediaNotificationEnabled = p[Keys.BROWSER_MEDIA_NOTIF_ENABLED] ?: true,
            torrentStopSeedingOnComplete = p[Keys.TORRENT_STOP_SEEDING_ON_COMPLETE] ?: true,
            torrentShareRatioLimit = (p[Keys.TORRENT_SHARE_RATIO_LIMIT] ?: 1.0f).coerceIn(0f, 10f),
            torrentDownloadSpeedLimitBytesPerSec = (p[Keys.TORRENT_DOWNLOAD_SPEED_LIMIT] ?: 0L).coerceAtLeast(0L),
            torrentUploadSpeedLimitBytesPerSec = (p[Keys.TORRENT_UPLOAD_SPEED_LIMIT] ?: 0L).coerceAtLeast(0L),
            torrentEncryptionMode = p[Keys.TORRENT_ENCRYPTION_MODE]?.takeIf { it in setOf("PREFER", "FORCE", "DISABLED") } ?: "PREFER",
            torrentWifiOnly = p[Keys.TORRENT_WIFI_ONLY] ?: false,
            torrentMaxConnections = (p[Keys.TORRENT_MAX_CONNECTIONS] ?: 100).coerceIn(20, 300),
            torrentSequentialDownloadDefault = p[Keys.TORRENT_SEQUENTIAL_DEFAULT] ?: false,
            autoCloseOnComplete = p[Keys.AUTO_CLOSE_ON_COMPLETE] ?: false,
            completionSoundEnabled = p[Keys.COMPLETION_SOUND_ENABLED] ?: false,
            completionVibrateEnabled = p[Keys.COMPLETION_VIBRATE_ENABLED] ?: false,
            analyticsResetAtMs = (p[Keys.ANALYTICS_RESET_AT] ?: 0L).coerceAtLeast(0L),
            groupRelatedDownloads = p[Keys.GROUP_RELATED_DOWNLOADS] ?: false,
            lastUpdateCheckAtMs = (p[Keys.LAST_UPDATE_CHECK_AT] ?: 0L).coerceAtLeast(0L),
            dismissedUpdateVersion = p[Keys.DISMISSED_UPDATE_VERSION].orEmpty(),
            pendingUpdateVersion = p[Keys.PENDING_UPDATE_VERSION].orEmpty()
        )
    }
    suspend fun setBrowserBarPosition(position: String) = edit {
        it[Keys.BROWSER_BAR_POSITION] = position
    }

    suspend fun setBrowserAdBlockLevel(level: String) = edit {
        it[Keys.BROWSER_ADBLOCK_LEVEL] = level
    }

    suspend fun setBrowserBlockPopups(enabled: Boolean) = edit {
        it[Keys.BROWSER_BLOCK_POPUPS] = enabled
    }

    suspend fun setBrowserForceDarkWeb(enabled: Boolean) = edit {
        it[Keys.BROWSER_FORCE_DARK_WEB] = enabled
    }

    suspend fun setBrowserForceHttps(enabled: Boolean) = edit {
        it[Keys.BROWSER_FORCE_HTTPS] = enabled
    }

    suspend fun setBrowserJavaScriptEnabled(enabled: Boolean) = edit {
        it[Keys.BROWSER_JS_ENABLED] = enabled
    }

    suspend fun setBrowserDesktopDefault(enabled: Boolean) = edit {
        it[Keys.BROWSER_DESKTOP_DEFAULT] = enabled
    }

    suspend fun toggleBrowserShieldAllowlist(host: String) {
        val normalized = host.trim().lowercase().removePrefix("www.")
        if (normalized.isBlank()) return
        edit { prefs ->
            val current = prefs[Keys.BROWSER_SHIELD_ALLOWLIST] ?: emptySet()
            prefs[Keys.BROWSER_SHIELD_ALLOWLIST] = if (normalized in current) {
                current - normalized
            } else {
                current + normalized
            }
        }
    }
    // Tylos Browser 2.0 - Start Page & Speed Dial
    suspend fun setBrowserStartBgMode(mode: String) = edit {
        it[Keys.BROWSER_START_BG_MODE] = mode
    }
    suspend fun setBrowserStartGradientId(gradientId: String) = edit {
        it[Keys.BROWSER_START_GRADIENT_ID] = gradientId
    }
    suspend fun setBrowserStartCustomColorHex(hex: String) = edit {
        it[Keys.BROWSER_START_CUSTOM_COLOR_HEX] = hex.trim()
    }

    suspend fun setBrowserStartCustomGradientColors(topHex: String, bottomHex: String) = edit {
        it[Keys.BROWSER_START_CUSTOM_COLOR_HEX] = topHex.trim()
        it[Keys.BROWSER_START_CUSTOM_COLOR_BOTTOM_HEX] = bottomHex.trim()
        it[Keys.BROWSER_START_GRADIENT_ID] = "CUSTOM"
        it[Keys.BROWSER_START_BG_MODE] = "GRADIENT"
    }

    suspend fun setBrowserStartWallpaperPath(path: String?) = edit {
        if (path.isNullOrBlank()) {
            it.remove(Keys.BROWSER_START_WALLPAPER_PATH)
        } else {
            it[Keys.BROWSER_START_WALLPAPER_PATH] = path
        }
    }
    suspend fun setBrowserStartWallpaperDim(dim: Float) = edit {
        it[Keys.BROWSER_START_WALLPAPER_DIM] = dim.coerceIn(0f, 0.85f)
    }

    suspend fun setBrowserStartWallpaperBlur(blur: Float) = edit {
        it[Keys.BROWSER_START_WALLPAPER_BLUR] = blur.coerceIn(0f, 24f)
    }

    suspend fun setBrowserStartShowBrand(show: Boolean) = edit {
        it[Keys.BROWSER_START_SHOW_BRAND] = show
    }

    suspend fun setBrowserStartShowSearch(show: Boolean) = edit {
        it[Keys.BROWSER_START_SHOW_SEARCH] = show
    }

    suspend fun setBrowserStartShowSpeedDial(show: Boolean) = edit {
        it[Keys.BROWSER_START_SHOW_SPEED_DIAL] = show
    }

    suspend fun setBrowserStartShowLiveTransfers(show: Boolean) = edit {
        it[Keys.BROWSER_START_SHOW_LIVE_TRANSFERS] = show
    }
    suspend fun setBrowserSpeedDialJson(json: String) = edit {
        it[Keys.BROWSER_SPEED_DIAL_JSON] = json
    }

    suspend fun incrementBrowserBlockedTrackers(delta: Long = 1L) {
        if (delta <= 0L) return
        edit { prefs ->
            val current = (prefs[Keys.BROWSER_TOTAL_BLOCKED_TRACKERS] ?: 0L).coerceAtLeast(0L)
            prefs[Keys.BROWSER_TOTAL_BLOCKED_TRACKERS] = current + delta
        }
    }
    suspend fun resetBrowserBlockedTrackers() = edit {
        it[Keys.BROWSER_TOTAL_BLOCKED_TRACKERS] = 0L
    }
    suspend fun setBrowserTextZoomPercent(percent: Int) = edit {
        it[Keys.BROWSER_TEXT_ZOOM_PERCENT] = percent.coerceIn(85, 150)
    }

    suspend fun setBrowserMediaNotificationEnabled(enabled: Boolean) = edit {
        it[Keys.BROWSER_MEDIA_NOTIF_ENABLED] = enabled
    }
    // Torrent & Magnet Engine
    suspend fun setTorrentStopSeedingOnComplete(enabled: Boolean) = edit {
        it[Keys.TORRENT_STOP_SEEDING_ON_COMPLETE] = enabled
    }

    suspend fun setTorrentShareRatioLimit(ratio: Float) = edit {
        it[Keys.TORRENT_SHARE_RATIO_LIMIT] = ratio.coerceIn(0f, 10f)
    }

    suspend fun setTorrentDownloadSpeedLimit(bytesPerSec: Long) = edit {
        it[Keys.TORRENT_DOWNLOAD_SPEED_LIMIT] = bytesPerSec.coerceAtLeast(0L)
    }

    suspend fun setTorrentUploadSpeedLimit(bytesPerSec: Long) = edit {
        it[Keys.TORRENT_UPLOAD_SPEED_LIMIT] = bytesPerSec.coerceAtLeast(0L)
    }

    suspend fun setTorrentEncryptionMode(mode: String) = edit {
        val safeMode = if (mode in setOf("PREFER", "FORCE", "DISABLED")) mode else "PREFER"
        it[Keys.TORRENT_ENCRYPTION_MODE] = safeMode
    }

    suspend fun setTorrentWifiOnly(enabled: Boolean) = edit {
        it[Keys.TORRENT_WIFI_ONLY] = enabled
    }

    suspend fun setTorrentMaxConnections(maxConnections: Int) = edit {
        it[Keys.TORRENT_MAX_CONNECTIONS] = maxConnections.coerceIn(20, 300)
    }

    suspend fun setTorrentSequentialDownloadDefault(enabled: Boolean) = edit {
        it[Keys.TORRENT_SEQUENTIAL_DEFAULT] = enabled
    }

    suspend fun setWifiOnly(enabled: Boolean) = edit { it[Keys.WIFI_ONLY] = enabled }
    suspend fun setMaxConcurrent(count: Int) = edit { it[Keys.MAX_CONCURRENT] = count.coerceIn(1, 8) }
    suspend fun setDefaultConnections(count: Int) = edit { it[Keys.DEFAULT_CONNECTIONS] = count.coerceIn(0, 16) }
    suspend fun setRetryMaxAttempts(attempts: Int) = edit {
        it[Keys.RETRY_MAX] = attempts.takeIf { value -> value == -1 || value == 0 || value in setOf(3, 5, 10, 20) } ?: 5
    }
    suspend fun setRetryBackoffBaseSeconds(seconds: Int) = edit {
        it[Keys.RETRY_BASE] = seconds.takeIf { value -> value in setOf(3, 5, 10, 15, 30) } ?: 15
    }
    suspend fun setGlobalSpeedLimit(bytesPerSec: Long) = edit { it[Keys.SPEED_LIMIT] = bytesPerSec.coerceAtLeast(0L) }
    suspend fun setDuplicatePolicy(policy: DuplicatePolicy) = edit { it[Keys.DUPLICATE_POLICY] = policy.name }
    suspend fun setAllowInsecureHttp(allow: Boolean) = edit { it[Keys.ALLOW_HTTP] = allow }
    suspend fun setNativeProxy(mode: String, host: String, port: Int, username: String, encryptedSecretBase64: String?) = edit {
        it[Keys.NATIVE_PROXY_MODE] = mode.takeIf { v -> v in setOf("OFF", "SYSTEM", "HTTP", "SOCKS5") } ?: "OFF"
        it[Keys.NATIVE_PROXY_HOST] = host.trim().take(253)
        it[Keys.NATIVE_PROXY_PORT] = port.coerceIn(0, 65535)
        it[Keys.NATIVE_PROXY_USERNAME] = username.take(256)
        if (encryptedSecretBase64.isNullOrBlank()) it.remove(Keys.NATIVE_PROXY_SECRET)
        else it[Keys.NATIVE_PROXY_SECRET] = encryptedSecretBase64
    }
    suspend fun setNativeProxyApplyToBrowser(enabled: Boolean) = edit {
        it[Keys.NATIVE_PROXY_APPLY_BROWSER] = enabled
    }
    suspend fun setSiteProfilesJson(value: String) = edit {
        it[Keys.SITE_PROFILES_JSON] = value.take(512_000)
    }
    suspend fun setPauseBelowBattery(percent: Int) = edit { it[Keys.PAUSE_BATTERY] = percent.coerceIn(0, 50) }
    suspend fun setDefaultDestinationTreeUri(uri: String?) = edit {
        if (uri == null) it.remove(Keys.DESTINATION_TREE) else it[Keys.DESTINATION_TREE] = uri
    }
    suspend fun setSafOnboardingDone(done: Boolean) = edit { it[Keys.SAF_ONBOARDING_DONE] = done }

    suspend fun mirrorLocaleTag(tag: String) = edit {
        it[Keys.LANGUAGE] = tag
    }

    suspend fun setLanguageTag(tag: String?) = edit {
        if (tag.isNullOrBlank()) it.remove(Keys.LANGUAGE) else it[Keys.LANGUAGE] = tag
    }
    suspend fun setCalendarSystem(system: CalendarSystem) = edit { it[Keys.CALENDAR] = system.name }
    suspend fun setClipboardMonitor(enabled: Boolean) = edit { it[Keys.CLIPBOARD_MONITOR] = enabled }
    suspend fun setAutoCloseOnComplete(enabled: Boolean) = edit { it[Keys.AUTO_CLOSE_ON_COMPLETE] = enabled }
    suspend fun setCompletionSoundEnabled(enabled: Boolean) = edit { it[Keys.COMPLETION_SOUND_ENABLED] = enabled }
    suspend fun setCompletionVibrateEnabled(enabled: Boolean) = edit { it[Keys.COMPLETION_VIBRATE_ENABLED] = enabled }
    suspend fun setAnalyticsResetAt(epochMs: Long) = edit { it[Keys.ANALYTICS_RESET_AT] = epochMs.coerceAtLeast(0L) }
    suspend fun setActiveTheme(id: String) = edit { it[Keys.ACTIVE_THEME_ID] = id }
    suspend fun setThemeMode(mode: ThemeMode) = edit { it[Keys.THEME_MODE] = mode.name }
    suspend fun setUsePersianFont(use: Boolean) = edit { it[Keys.USE_PERSIAN_FONT] = use }
    suspend fun setFontScale(scale: Float) = edit { it[Keys.FONT_SCALE] = scale.coerceIn(0.85f, 1.35f) }
    suspend fun setLayoutDensity(density: LayoutDensity) = edit { it[Keys.LAYOUT_DENSITY] = density.name }
    suspend fun setAnimationLevel(level: AnimationLevel) = edit { it[Keys.ANIMATION_LEVEL] = level.name }
    suspend fun setCornerStyle(style: CornerStyle) = edit { it[Keys.CORNER_STYLE] = style.name }
    suspend fun setProgressStyle(style: ProgressStyle) = edit { it[Keys.PROGRESS_STYLE] = style.name }
    suspend fun setLogRetention(policy: LogRetentionPolicy) = edit { it[Keys.LOG_RETENTION] = policy.name }
    suspend fun setScheduleMode(mode: ScheduleMode) = edit { it[Keys.SCHEDULE_MODE] = mode.name }
    suspend fun setExportIncludeFullUrls(include: Boolean) = edit { it[Keys.EXPORT_INCLUDE_FULL_URLS] = include }
    suspend fun setDefaultSearchEngine(engineId: String) = edit { it[Keys.DEFAULT_SEARCH_ENGINE] = engineId }

    // Smart Auto-Renaming & Folder Routing
    suspend fun setAutoRenameEnabled(enabled: Boolean) = edit { it[Keys.AUTO_RENAME_ENABLED] = enabled }
    suspend fun setAutoRenameExtractUrlParams(enabled: Boolean) = edit { it[Keys.AUTO_RENAME_EXTRACT_URL_PARAMS] = enabled }
    suspend fun setAutoRenamePattern(pattern: String) = edit {
        val cleaned = pattern.trim().ifBlank { SmartAutoRenamer.DEFAULT_PATTERN }
        it[Keys.AUTO_RENAME_PATTERN] = cleaned
    }
    suspend fun incrementAutoRenameCounter(): Int = reserveAutoRenameRange(1)

    suspend fun reserveAutoRenameRange(count: Int): Int {
        val safeCount = count.coerceAtLeast(1)
        var startAssigned = 1
        edit { prefs ->
            val current = (prefs[Keys.AUTO_RENAME_COUNTER] ?: 1).coerceAtLeast(1)
            startAssigned = current
            prefs[Keys.AUTO_RENAME_COUNTER] = current + safeCount
        }
        return startAssigned
    }
    suspend fun resetAutoRenameCounter() = edit { it[Keys.AUTO_RENAME_COUNTER] = 1 }
    suspend fun setFolderRoutingEnabled(enabled: Boolean) = edit { it[Keys.FOLDER_ROUTING_ENABLED] = enabled }
    suspend fun setGroupRelatedDownloads(enabled: Boolean) = edit { it[Keys.GROUP_RELATED_DOWNLOADS] = enabled }
    suspend fun setLastUpdateCheckAt(epochMs: Long) = edit {
        it[Keys.LAST_UPDATE_CHECK_AT] = epochMs.coerceAtLeast(0L)
    }
    suspend fun setDismissedUpdateVersion(version: String) = edit {
        val cleaned = version.trim()
        if (cleaned.isEmpty()) {
            it.remove(Keys.DISMISSED_UPDATE_VERSION)
        } else {
            it[Keys.DISMISSED_UPDATE_VERSION] = cleaned
        }
    }
    suspend fun setPendingUpdateVersion(version: String) = edit {
        val cleaned = version.trim()
        if (cleaned.isEmpty()) {
            it.remove(Keys.PENDING_UPDATE_VERSION)
        } else {
            it[Keys.PENDING_UPDATE_VERSION] = cleaned
        }
    }
    suspend fun setWifiCapEnabled(enabled: Boolean) = edit { it[Keys.WIFI_CAP_ENABLED] = enabled }
    suspend fun setWifiCapBytes(bytes: Long) = edit { it[Keys.WIFI_CAP_BYTES] = bytes.coerceAtLeast(0L) }
    suspend fun setCellularCapEnabled(enabled: Boolean) = edit { it[Keys.CELLULAR_CAP_ENABLED] = enabled }
    suspend fun setCellularCapBytes(bytes: Long) = edit { it[Keys.CELLULAR_CAP_BYTES] = bytes.coerceAtLeast(0L) }
    suspend fun setDataCapUsage(wifiUsedBytes: Long, cellularUsedBytes: Long) = edit {
        it[Keys.WIFI_USED_BYTES] = wifiUsedBytes.coerceAtLeast(0L)
        it[Keys.CELLULAR_USED_BYTES] = cellularUsedBytes.coerceAtLeast(0L)
    }

    // Smart Scheduler
    suspend fun setSmartScheduleEnabled(enabled: Boolean) = edit {
        it[Keys.SMART_SCHEDULE_ENABLED] = enabled
    }

    suspend fun setSmartScheduleWindow(
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int
    ) = edit {
        it[Keys.SMART_SCHEDULE_START_HOUR] = startHour.coerceIn(0, 23)
        it[Keys.SMART_SCHEDULE_START_MINUTE] = startMinute.coerceIn(0, 59)
        it[Keys.SMART_SCHEDULE_END_HOUR] = endHour.coerceIn(0, 23)
        it[Keys.SMART_SCHEDULE_END_MINUTE] = endMinute.coerceIn(0, 59)
    }

    suspend fun setSmartScheduleStopAfterQueue(stopAfterQueue: Boolean) = edit {
        it[Keys.SMART_SCHEDULE_STOP_AFTER_QUEUE] = stopAfterQueue
    }
    // Floating Speed Window
    suspend fun setFloatingSpeedWindowEnabled(enabled: Boolean) = edit {
        it[Keys.FLOATING_SPEED_ENABLED] = enabled
    }

    suspend fun setFloatingSpeedOnlyWhenActive(onlyWhenActive: Boolean) = edit {
        it[Keys.FLOATING_SPEED_ONLY_ACTIVE] = onlyWhenActive
    }

    suspend fun setFloatingSpeedPosition(x: Int, y: Int) = edit {
        it[Keys.FLOATING_SPEED_X] = x
        it[Keys.FLOATING_SPEED_Y] = y
    }
    suspend fun recordDataSyncUsage(millisDelta: Long, now: Long) = edit {
        val windowStart = it[Keys.DATASYNC_WINDOW] ?: 0L
        val dayMillis = 24L * 60 * 60 * 1000
        if (now - windowStart >= dayMillis) {
            it[Keys.DATASYNC_WINDOW] = now
            it[Keys.DATASYNC_MILLIS] = millisDelta
        } else {
            it[Keys.DATASYNC_MILLIS] = (it[Keys.DATASYNC_MILLIS] ?: 0L) + millisDelta
        }
    }

    private suspend fun edit(block: (MutablePreferences) -> Unit) {
        context.settingsDataStore.edit(block)
    }
}

@Singleton
class TransientSecretStore @Inject constructor() {
    private val inMemoryFallback = ConcurrentHashMap<String, ByteArray>()

    fun seal(aliasKey: String, plainText: String): ByteArray {
        val bytes = plainText.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            inMemoryFallback[aliasKey] = bytes
            return aliasKey.toByteArray(Charsets.UTF_8)
        }
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(bytes)
            byteArrayOf(iv.size.toByte()) + iv + encrypted
        }.getOrElse {
            inMemoryFallback[aliasKey] = bytes
            aliasKey.toByteArray(Charsets.UTF_8)
        }
    }

    fun unseal(blob: ByteArray?): String? {
        if (blob == null || blob.isEmpty()) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            val key = blob.toString(Charsets.UTF_8)
            return inMemoryFallback[key]?.toString(Charsets.UTF_8)
        }
        return runCatching {
            val ivLen = blob[0].toInt() and 0xFF
            if (blob.size <= 1 + ivLen) {
                val key = blob.toString(Charsets.UTF_8)
                return inMemoryFallback[key]?.toString(Charsets.UTF_8)
            }
            val iv = blob.copyOfRange(1, 1 + ivLen)
            val cipherText = blob.copyOfRange(1 + ivLen, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            cipher.doFinal(cipherText).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    fun purge(aliasKey: String) {
        inMemoryFallback.remove(aliasKey)
    }

    private fun getOrCreateKey(): SecretKey {
        val alias = "tylos_transient_req_key"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}

interface TransferHostLauncher {
    suspend fun ensureHostRunning()
}
@Singleton
class QueueWakeSignal @Inject constructor() {
    private val channel = Channel<Unit>(Channel.CONFLATED)

    fun notifyQueueChanged() {
        channel.trySend(Unit)
    }

    suspend fun awaitWakeOrTimeout(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) {
            channel.receive()
        }
    }
}

@Singleton
class HostLauncherRegistry @Inject constructor(
    private val implProvider: Provider<TransferHostLauncherImpl>,
    private val queueWakeSignal: QueueWakeSignal
) : TransferHostLauncher {
    @Volatile
    var delegate: TransferHostLauncher? = null

    override suspend fun ensureHostRunning() {
        queueWakeSignal.notifyQueueChanged()
        val target = delegate ?: implProvider.get().also { delegate = it }
        target.ensureHostRunning()
    }
}
@Singleton
class DownloadRepository @Inject constructor(
    private val dao: DownloadDao,
    private val segmentDao: SegmentDao,
    private val stagingManager: StagingManager,
    private val credentialStore: TransientCredentialStore,
    private val activeCalls: ActiveTransferRegistry,
    private val hostLauncher: HostLauncherRegistry,
    private val queueWakeSignal: QueueWakeSignal,
    private val metadataProbeQueue: MetadataProbeQueue
) {
    data class BatchEnqueueItem(
        val entity: DownloadEntity,
        val userAgent: String? = null,
        val referer: String? = null,
        val originHost: String? = null,
        val rawCookie: String? = null
    )
    fun observe(id: Long): Flow<DownloadEntity?> = dao.observeById(id)
    fun observeAll(): Flow<List<DownloadEntity>> = dao.observeAll()

    fun observeActive(): Flow<List<DownloadEntity>> =
        dao.observeByStatus(listOf(DownloadStatus.ACTIVE, DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING))

    fun observeQueued(): Flow<List<DownloadEntity>> =
        dao.observeByStatus(listOf(DownloadStatus.QUEUED))

    fun observePaused(): Flow<List<DownloadEntity>> =
        dao.observeByStatus(listOf(DownloadStatus.PAUSED))

    fun observeCompleted(): Flow<List<DownloadEntity>> =
        dao.observeByStatus(listOf(DownloadStatus.COMPLETED))

    fun observeCompletedFiltered(category: String, sort: String): Flow<List<DownloadEntity>> =
        dao.observeCompletedFiltered(category, sort)

    fun observeTotalCompletedBytes(): Flow<Long> = dao.observeTotalCompletedBytes()

    fun observeFailed(): Flow<List<DownloadEntity>> =
        dao.observeByStatus(listOf(DownloadStatus.FAILED, DownloadStatus.CANCELLED))

    fun observeActiveCount(): Flow<Int> = dao.observeActiveCount()
    suspend fun enqueue(
        entity: DownloadEntity,
        userAgent: String? = null,
        referer: String? = null,
        originHost: String? = null,
        rawCookie: String? = null,
        startImmediately: Boolean = true
    ): Long {
        val orderedEntity = if (entity.queueOrder == entity.createdAt) {
            val nextOrder = maxOf(entity.createdAt, dao.maxQueueOrder() + 1L)
            entity.copy(queueOrder = nextOrder)
        } else {
            entity
        }
        val id = dao.insert(orderedEntity)
        if (!userAgent.isNullOrBlank() || !referer.isNullOrBlank() || !rawCookie.isNullOrBlank()) {
            credentialStore.store(
                downloadId = id,
                url = orderedEntity.url,
                userAgent = userAgent,
                referer = referer,
                cookieHeader = rawCookie
            )
        }
        if (startImmediately && orderedEntity.status == DownloadStatus.QUEUED && orderedEntity.scheduledAt == null) {
            hostLauncher.ensureHostRunning()
        }
        if ((orderedEntity.status == DownloadStatus.PAUSED || orderedEntity.status == DownloadStatus.QUEUED) &&
            orderedEntity.totalBytes == null
        ) {
            metadataProbeQueue.enqueue(listOf(id))
        }
        return id
    }

    suspend fun enqueueBatch(
        items: List<BatchEnqueueItem>,
        startImmediately: Boolean
    ): List<Long> {
        if (items.isEmpty()) return emptyList()
        val ids = dao.insertAll(items.map { it.entity })
        val probeIds = ArrayList<Long>()
        items.forEachIndexed { idx, item ->
            val id = ids[idx]
            if (!item.userAgent.isNullOrBlank() || !item.referer.isNullOrBlank() || !item.rawCookie.isNullOrBlank()) {
                credentialStore.store(
                    downloadId = id,
                    url = item.entity.url,
                    userAgent = item.userAgent,
                    referer = item.referer,
                    cookieHeader = item.rawCookie
                )
            }
            if ((item.entity.status == DownloadStatus.PAUSED || item.entity.status == DownloadStatus.QUEUED) &&
                item.entity.totalBytes == null
            ) {
                probeIds += id
            }
        }
        val hasRunnable = items.any {
            it.entity.status == DownloadStatus.QUEUED && it.entity.scheduledAt == null
        }
        if (startImmediately && hasRunnable) {
            hostLauncher.ensureHostRunning()
        }
        if (probeIds.isNotEmpty()) {
            metadataProbeQueue.enqueue(probeIds)
        }
        return ids
    }

    suspend fun pauseMany(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        var pausedQueued = 0
        var pausedActive = 0
        ids.distinct().chunked(500).forEach { chunk ->
            pausedQueued += dao.pauseQueuedByIds(chunk, PauseReason.USER)
            pausedActive += dao.requestPauseActiveByIds(chunk)
            chunk.forEach { id -> activeCalls.cancelAll(id) }
        }
        if (pausedActive > 0) {
            queueWakeSignal.notifyQueueChanged()
            hostLauncher.ensureHostRunning()
        }
        return pausedQueued + pausedActive
    }
    suspend fun resumeMany(ids: Collection<Long>, manualOverride: Boolean = true): Int {
        if (ids.isEmpty()) return 0
        var resumed = 0
        ids.distinct().chunked(500).forEach { chunk ->
            resumed += dao.prepareForResumeByIds(chunk, manualOverride)
        }
        if (resumed > 0) {
            hostLauncher.ensureHostRunning()
        }
        return resumed
    }
    suspend fun hasActiveTransfers(): Boolean = dao.activeTransferIds().isNotEmpty()

    suspend fun hasPendingQueue(): Boolean = dao.pendingQueueCount() > 0

    suspend fun wakeQueue() {
        queueWakeSignal.notifyQueueChanged()
        hostLauncher.ensureHostRunning()
    }

    suspend fun pauseAll(): Int {
        val activeIds = dao.activeTransferIds()
        val pausedQueued = dao.pauseAllQueuedWithReason(PauseReason.USER)
        val pausedActive = dao.requestPauseAllActive()
        activeIds.forEach { id -> activeCalls.cancelAll(id) }
        if (pausedActive > 0) {
            queueWakeSignal.notifyQueueChanged()
            hostLauncher.ensureHostRunning()
        }
        return pausedQueued + pausedActive
    }
    suspend fun resumeAllPaused(includeScheduled: Boolean = false, manualOverride: Boolean = false): Int {
        val resumed = if (includeScheduled) {
            dao.resumeAllPaused(manualOverride)
        } else {
            dao.resumeAllUserPaused(manualOverride)
        }
        if (resumed > 0) {
            hostLauncher.ensureHostRunning()
        }
        return resumed
    }

    suspend fun scheduleMany(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        var scheduledIdle = 0
        var scheduledActive = 0
        ids.distinct().chunked(500).forEach { chunk ->
            scheduledIdle += dao.scheduleIdleByIds(chunk)
            scheduledActive += dao.requestScheduleActiveByIds(chunk)
            chunk.forEach { id -> activeCalls.cancelAll(id) }
        }
        if (scheduledActive > 0) {
            queueWakeSignal.notifyQueueChanged()
            hostLauncher.ensureHostRunning()
        }
        return scheduledIdle + scheduledActive
    }

    suspend fun unscheduleMany(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        var updated = 0
        ids.distinct().chunked(500).forEach { chunk ->
            updated += dao.unscheduleByIds(chunk)
        }
        return updated
    }
    suspend fun findPreProbeDuplicates(host: String, path: String): List<DownloadEntity> =
        dao.findByHostAndPath(host, path)

    suspend fun findPostProbeDuplicate(normalizedKey: String): DownloadEntity? =
        dao.findByNormalizedKey(normalizedKey)

    suspend fun pause(id: Long) {
        val pausedQueued = dao.pauseQueuedImmediately(id)
        if (pausedQueued > 0) {
            activeCalls.cancelAll(id)
        } else if (dao.requestPauseActive(id) > 0) {
            activeCalls.cancelAll(id)
            hostLauncher.ensureHostRunning()
        } else {
            activeCalls.cancelAll(id)
        }
    }
    suspend fun resume(id: Long, manualOverride: Boolean = true) {
        if (dao.prepareForResume(id, manualOverride) > 0) {
            hostLauncher.ensureHostRunning()
        }
    }

    suspend fun cancel(id: Long) {
        val cancelledIdle = dao.cancelIdleImmediately(id)
        if (cancelledIdle > 0) {
            activeCalls.cancelAll(id)
            credentialStore.purge(id)
            runCatching { segmentDao.deleteForDownload(id) }
            runCatching { stagingManager.delete(id) }
            runCatching { stagingManager.deleteTorrentMeta(id) }
        } else if (dao.requestCancelActive(id) > 0) {
            activeCalls.cancelAll(id)
            credentialStore.purge(id)
            hostLauncher.ensureHostRunning()
        } else {
            activeCalls.cancelAll(id)
            credentialStore.purge(id)
        }
    }


    suspend fun start(id: Long) = command(id, RequestedAction.START)
    suspend fun revalidate(id: Long, manualOverride: Boolean = true) {
        if (dao.requestRevalidate(id, manualOverride) > 0) hostLauncher.ensureHostRunning()
    }

    suspend fun restart(id: Long, manualOverride: Boolean = true) {
        if (dao.requestRestart(id, manualOverride) > 0) hostLauncher.ensureHostRunning()
    }

    fun observeRecoveryItems(): Flow<List<DownloadEntity>> = dao.observeRecoveryItems()
    fun observeDistinctCategories(): Flow<List<FileCategory>> = dao.observeDistinctCategories()

    suspend fun retry(id: Long, manualOverride: Boolean = true) {
        if (dao.requestRetry(id, manualOverride) > 0) {
            hostLauncher.ensureHostRunning()
        } else if (dao.getById(id)?.status == DownloadStatus.QUEUED) {
            hostLauncher.ensureHostRunning()
        }
    }

    suspend fun refreshUrl(id: Long, newUrl: String, newHost: String, newPath: String) {
        credentialStore.purge(id)
        if (dao.refreshExpiredUrl(id, newUrl, newHost, newPath) > 0) {
            hostLauncher.ensureHostRunning()
        }
    }

    suspend fun deleteRecord(id: Long) {
        val existing = dao.getById(id)
        activeCalls.cancelAll(id)
        credentialStore.purge(id)
        runCatching { segmentDao.deleteForDownload(id) }
        if (existing?.status != DownloadStatus.COMPLETED) {
            runCatching { stagingManager.delete(id) }
        }
        runCatching { stagingManager.deleteTorrentMeta(id) }
        dao.deleteById(id)
    }
    private suspend fun command(id: Long, action: RequestedAction) {
        val written = dao.requestAction(id, action)
        if (written > 0 && action.wakesHost) hostLauncher.ensureHostRunning()
    }
}
