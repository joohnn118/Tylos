package com.udm.data

import kotlinx.serialization.Serializable

@Serializable
data class UdmExportEnvelope(
    val exportSchemaVersion: Int = CURRENT_VERSION,
    val exportedAtEpochMs: Long,
    val downloads: List<DownloadExportDto> = emptyList(),
    val themeProfiles: List<ThemeProfileExportDto> = emptyList(),
    val settings: SettingsExportDto? = null
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

@Serializable
data class DownloadExportDto(
    val displayUrl: String,
    val fullUrl: String? = null,
    val fileName: String,
    val totalBytes: Long?,
    val status: String,
    val completedAtEpochMs: Long?
)

@Serializable
data class ThemeProfileExportDto(
    val name: String,
    val tokensJson: String
)

@Serializable
data class SettingsExportDto(
    val wifiOnlyEnabled: Boolean,
    val maxConcurrentDownloads: Int,
    val themeMode: String,
    val calendarSystem: String,
    val logRetentionPolicy: String
)
