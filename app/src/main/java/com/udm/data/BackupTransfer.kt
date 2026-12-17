package com.udm.data

import android.content.Context
import android.net.Uri
import com.udm.capture.UrlValidator
import com.udm.common.*
import com.udm.designsystem.ThemeTokens
import com.udm.network.CapabilityProber
import com.udm.storage.FileNameSanitizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DataExporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val exportDao: ExportDao,
    private val settingsDataStore: SettingsDataStore,
    private val dispatchers: AppDispatchers
) {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    sealed interface ExportOutcome {
        data class Success(
            val downloadCount: Int,
            val themeCount: Int,
            val redactedUrlCount: Int
        ) : ExportOutcome

        data class Failure(val reason: String) : ExportOutcome
    }

    suspend fun buildPayload(includeFullUrls: Boolean): Pair<UdmExportEnvelope, Int> =
        withContext(dispatchers.io) {
            val downloads = exportDao.allDownloads()
            val customThemes = exportDao.allThemeProfiles().filter { !it.isBuiltIn }
            val currentSettings = settingsDataStore.settings.first()

            var redactedCount = 0
            val downloadDtos = downloads.map { entity ->
                val stripped = UrlRedactor.strip(entity.url)
                if (stripped.hadCredentials) redactedCount++
                DownloadExportDto(
                    displayUrl = stripped.redacted,
                    fullUrl = if (includeFullUrls) entity.url else null,
                    fileName = entity.fileName,
                    totalBytes = entity.totalBytes,
                    status = entity.status.name,
                    completedAtEpochMs = entity.finishedAt
                )
            }

            val themeDtos = customThemes.map { profile ->
                ThemeProfileExportDto(
                    name = profile.name,
                    tokensJson = profile.tokensJson
                )
            }

            val settingsDto = SettingsExportDto(
                wifiOnlyEnabled = currentSettings.wifiOnlyEnabled,
                maxConcurrentDownloads = currentSettings.maxConcurrentDownloads,
                themeMode = currentSettings.themeMode.name,
                calendarSystem = currentSettings.calendarSystem.name,
                logRetentionPolicy = currentSettings.logRetentionPolicy.name
            )

            val envelope = UdmExportEnvelope(
                exportSchemaVersion = UdmExportEnvelope.CURRENT_VERSION,
                exportedAtEpochMs = System.currentTimeMillis(),
                downloads = downloadDtos,
                themeProfiles = themeDtos,
                settings = settingsDto
            )
            envelope to redactedCount
        }

    suspend fun exportToJsonString(includeFullUrls: Boolean): String {
        val (envelope, _) = buildPayload(includeFullUrls)
        return json.encodeToString(envelope)
    }

    suspend fun exportToUri(targetUri: Uri, includeFullUrls: Boolean): ExportOutcome =
        withContext(dispatchers.io) {
            runCatching {
                val (envelope, redactedCount) = buildPayload(includeFullUrls)
                val serialized = json.encodeToString(envelope)

                val outStream = runCatching {
                    context.contentResolver.openOutputStream(targetUri, "wt")
                }.getOrNull()
                    ?: context.contentResolver.openOutputStream(targetUri, "w")
                    ?: return@withContext ExportOutcome.Failure("Could not open destination file for writing.")

                outStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(serialized)
                    writer.flush()
                }

                ExportOutcome.Success(
                    downloadCount = envelope.downloads.size,
                    themeCount = envelope.themeProfiles.size,
                    redactedUrlCount = redactedCount
                )
            }.getOrElse { err ->
                RedactingLogger.w("DataExporter", "Export failed: ${err.javaClass.simpleName}")
                ExportOutcome.Failure(err.message ?: "Export failed.")
            }
        }
}

@Singleton
class DataImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadDao: DownloadDao,
    private val themeProfileDao: ThemeProfileDao,
    private val settingsDataStore: SettingsDataStore,
    private val dispatchers: AppDispatchers
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    sealed interface ImportOutcome {
        data class Success(
            val importedDownloads: Int,
            val skippedDuplicates: Int,
            val importedThemes: Int
        ) : ImportOutcome

        data class UnsupportedVersion(val foundVersion: Int) : ImportOutcome
        data class InvalidFormat(val reason: String) : ImportOutcome
    }

    suspend fun importFromUri(sourceUri: Uri): ImportOutcome = withContext(dispatchers.io) {
        val rawText = runCatching {
            context.contentResolver.openInputStream(sourceUri)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
        }.getOrNull() ?: return@withContext ImportOutcome.InvalidFormat("Could not read selected file.")

        importFromJsonString(rawText)
    }

    suspend fun importFromJsonString(rawJson: String): ImportOutcome = withContext(dispatchers.io) {
        val envelope = runCatching {
            json.decodeFromString<UdmExportEnvelope>(rawJson)
        }.getOrElse { err ->
            return@withContext ImportOutcome.InvalidFormat(err.message ?: "Malformed JSON backup.")
        }

        if (envelope.exportSchemaVersion > UdmExportEnvelope.CURRENT_VERSION || envelope.exportSchemaVersion < 1) {
            return@withContext ImportOutcome.UnsupportedVersion(envelope.exportSchemaVersion)
        }

        val currentSettings = settingsDataStore.settings.first()
        var importedThemes = 0
        val existingThemeNames = themeProfileDao.observeAll().first().map { it.name }.toMutableSet()
        val now = System.currentTimeMillis()

        envelope.themeProfiles.forEach { dto ->
            val trimmedName = dto.name.trim()
            if (trimmedName.isNotEmpty() &&
                trimmedName !in existingThemeNames &&
                ThemeTokens.fromJson(dto.tokensJson) != null
            ) {
                themeProfileDao.upsert(
                    ThemeProfileEntity(
                        id = "custom_${now}_$importedThemes",
                        name = trimmedName,
                        tokensJson = dto.tokensJson,
                        isBuiltIn = false,
                        updatedAt = now
                    )
                )
                existingThemeNames.add(trimmedName)
                importedThemes++
            }
        }

        var importedDownloads = 0
        var skippedDuplicates = 0

        envelope.downloads.forEachIndexed { index, dto ->
            val rawCandidate = dto.fullUrl?.takeIf { it.isNotBlank() } ?: dto.displayUrl
            val verdict = UrlValidator.validate(rawCandidate) as? UrlValidator.Verdict.Valid
                ?: return@forEachIndexed
            if (verdict.isHttp && !currentSettings.allowInsecureHttp) return@forEachIndexed

            val (host, path) = CapabilityProber.parseHostAndPath(verdict.normalised)
            if (host.isBlank()) return@forEachIndexed

            if (downloadDao.findByHostAndPath(host, path).isNotEmpty()) {
                skippedDuplicates++
                return@forEachIndexed
            }

            val safeName = FileNameSanitizer.sanitize(dto.fileName.ifBlank { "download.bin" })
            val category = CapabilityProber.classifyCategory(safeName, null)

            downloadDao.insert(
                DownloadEntity(
                    url = verdict.normalised,
                    host = host,
                    path = path,
                    fileName = safeName,
                    category = category,
                    status = DownloadStatus.PAUSED,
                    pauseReason = PauseReason.USER,
                    requestedAction = RequestedAction.NONE,
                    totalBytes = dto.totalBytes,
                    downloadedBytes = 0L,
                    connectionCount = currentSettings.defaultConnectionsPerDownload,
                    allowInsecureHttp = verdict.isHttp,
                    destinationTreeUri = currentSettings.defaultDestinationTreeUri,
                    createdAt = now + index
                )
            )
            importedDownloads++
        }

        envelope.settings?.let { s ->
            settingsDataStore.setWifiOnly(s.wifiOnlyEnabled)
            settingsDataStore.setMaxConcurrent(s.maxConcurrentDownloads)
            runCatching { ThemeMode.valueOf(s.themeMode) }.getOrNull()?.let {
                settingsDataStore.setThemeMode(it)
            }
            runCatching { CalendarSystem.valueOf(s.calendarSystem) }.getOrNull()?.let {
                settingsDataStore.setCalendarSystem(it)
            }
            runCatching { LogRetentionPolicy.valueOf(s.logRetentionPolicy) }.getOrNull()?.let {
                settingsDataStore.setLogRetention(it)
            }
        }

        ImportOutcome.Success(
            importedDownloads = importedDownloads,
            skippedDuplicates = skippedDuplicates,
            importedThemes = importedThemes
        )
    }
}
