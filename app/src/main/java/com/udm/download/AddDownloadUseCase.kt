package com.udm.download

import com.udm.capture.UrlValidator
import com.udm.common.*
import com.udm.data.*
import com.udm.network.CapabilityProber
import com.udm.network.NativeProxyController
import com.udm.storage.FileNameSanitizer
import com.udm.storage.SmartAutoRenamer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject

class AddDownloadUseCase @Inject constructor(
    private val downloadDao: DownloadDao,
    private val repository: DownloadRepository,
    private val settings: SettingsDataStore,
    private val credentialStore: TransientCredentialStore,
    private val smartScheduleController: SmartScheduleController,
    private val nativeProxyController: NativeProxyController,
    private val dispatchers: AppDispatchers
) {
    data class Request(
        val url: String,
        val suggestedName: String? = null,
        val priority: DownloadPriority = DownloadPriority.NORMAL,
        val allowInsecureHttp: Boolean = false,
        val destinationTreeUri: String? = null,
        val expectedSha256: String? = null,
        val acceptDuplicateWarning: Boolean = false,
        val userAgent: String? = null,
        val referer: String? = null,
        val cookieHeader: String? = null,
        val isPrivate: Boolean = false,
        val enqueueMode: EnqueueMode = EnqueueMode.START_NOW,
        val proxyMode: PerLinkProxyMode = PerLinkProxyMode.DEFAULT,
        val proxyHost: String? = null,
        val proxyPort: Int = 0,
        val proxyUsername: String? = null,
        val proxyPassword: String? = null,
        val originPageUrl: String? = null
    )
    sealed interface Outcome {
        data class Created(val id: Long) : Outcome
        data class DuplicateWarning(val newId: Long, val existingId: Long) : Outcome
        data object InvalidUrl : Outcome
        data object InsecureHttpRefused : Outcome
    }

    private data class PreparedEntry(
        val originalIndex: Int,
        val request: Request,
        val normalizedUrl: String,
        val host: String,
        val path: String,
        val baseName: String,
        val category: FileCategory,
        val needsAutoRenameSeq: Boolean,
        val duplicateExistingId: Long?
    )

    suspend fun add(request: Request): Outcome =
        addAll(listOf(request)).first().second
    suspend fun refreshExpiredDownload(downloadId: Long, request: Request): Outcome =
        withContext(dispatchers.io) {
            val verdict = UrlValidator.validate(request.url)
            if (verdict !is UrlValidator.Verdict.Valid) return@withContext Outcome.InvalidUrl

            val existing = downloadDao.getById(downloadId)
            val allowHttp = request.allowInsecureHttp || existing?.allowInsecureHttp == true
            if (verdict.isHttp && !allowHttp) return@withContext Outcome.InsecureHttpRefused

            val (host, path) = CapabilityProber.parseHostAndPath(verdict.normalised)
            if (host.isBlank()) return@withContext Outcome.InvalidUrl

            if (existing == null) return@withContext add(request)

            credentialStore.purge(downloadId)
            if (!request.userAgent.isNullOrBlank() ||
                !request.referer.isNullOrBlank() ||
                !request.cookieHeader.isNullOrBlank()
            ) {
                credentialStore.store(
                    downloadId = downloadId,
                    url = verdict.normalised,
                    userAgent = request.userAgent,
                    referer = request.referer,
                    cookieHeader = request.cookieHeader
                )
            }

            val cleanOrigin = request.originPageUrl?.trim()?.takeIf { it.isNotBlank() }
            val updated = downloadDao.refreshExpiredUrl(
                id = existing.id,
                newUrl = verdict.normalised,
                newHost = host,
                newPath = path,
                originPageUrl = cleanOrigin
            )
            if (updated == 0) {
                return@withContext add(request)
            }

            repository.start(existing.id)
            Outcome.Created(existing.id)
        }
    suspend fun addAll(requests: List<Request>): List<Pair<String, Outcome>> =
        withContext(dispatchers.io) {
            if (requests.isEmpty()) return@withContext emptyList()

            val appSettings = settings.settings.first()
            val now = System.currentTimeMillis()
            val scheduleAllowedNow = !appSettings.smartScheduleEnabled || smartScheduleController.isWithinWindow(
                nowMs = now,
                startHour = appSettings.smartScheduleStartHour,
                startMinute = appSettings.smartScheduleStartMinute,
                endHour = appSettings.smartScheduleEndHour,
                endMinute = appSettings.smartScheduleEndMinute
            )

            val outcomes = arrayOfNulls<Outcome>(requests.size)
            val prepared = ArrayList<PreparedEntry>(requests.size)

            requests.forEachIndexed { idx, request ->
                val verdict = UrlValidator.validate(request.url)
                if (verdict !is UrlValidator.Verdict.Valid) {
                    outcomes[idx] = Outcome.InvalidUrl
                    return@forEachIndexed
                }
                if (verdict.isHttp && !request.allowInsecureHttp) {
                    outcomes[idx] = Outcome.InsecureHttpRefused
                    return@forEachIndexed
                }

                val (host, path) = CapabilityProber.parseHostAndPath(verdict.normalised)
                if (host.isBlank()) {
                    outcomes[idx] = Outcome.InvalidUrl
                    return@forEachIndexed
                }

                val hasExplicitName = !request.suggestedName.isNullOrBlank()
                val baseName = if (hasExplicitName) {
                    SmartAutoRenamer.repairName(request.suggestedName!!, verdict.normalised)
                } else {
                    SmartAutoRenamer.inferFromUrl(
                        rawUrl = verdict.normalised,
                        extractUrlParams = appSettings.autoRenameExtractUrlParams
                    ) ?: FileNameSanitizer.sanitize(path.substringAfterLast('/').ifBlank { "download" })
                }

                val initialCategory = CapabilityProber.classifyCategory(baseName, null)
                val existingId = if (!request.acceptDuplicateWarning) {
                    downloadDao.findByHostAndPath(host, path)
                        .firstOrNull { it.status != DownloadStatus.CANCELLED }
                        ?.id
                } else {
                    null
                }

                prepared += PreparedEntry(
                    originalIndex = idx,
                    request = request,
                    normalizedUrl = verdict.normalised,
                    host = host,
                    path = path,
                    baseName = baseName,
                    category = initialCategory,
                    needsAutoRenameSeq = !hasExplicitName && appSettings.autoRenameEnabled,
                    duplicateExistingId = existingId
                )
            }

            if (prepared.isEmpty()) {
                return@withContext requests.mapIndexed { idx, req ->
                    req.url to (outcomes[idx] ?: Outcome.InvalidUrl)
                }
            }

            val orderedPrepared = if (prepared.size > 1) {
                NaturalSort.sorted(prepared) { "${it.baseName}\u0000${it.normalizedUrl}" }
            } else {
                prepared
            }

            val autoRenameCount = orderedPrepared.count { it.needsAutoRenameSeq }
            var nextSeq = if (autoRenameCount > 0) {
                settings.reserveAutoRenameRange(autoRenameCount)
            } else {
                1
            }

            val baseQueueOrder = maxOf(now, downloadDao.maxQueueOrder() + 1L)
            val batchItems = ArrayList<DownloadRepository.BatchEnqueueItem>(orderedPrepared.size)
            var shouldWakeHost = false

            orderedPrepared.forEachIndexed { orderIdx, entry ->
                val finalName = if (entry.needsAutoRenameSeq) {
                    val assignedSeq = nextSeq++
                    SmartAutoRenamer.applyPattern(
                        originalFileName = entry.baseName,
                        sourceUrl = entry.normalizedUrl,
                        pattern = appSettings.autoRenamePattern,
                        sequenceNumber = assignedSeq,
                        calendarSystem = appSettings.calendarSystem,
                        category = entry.category
                    )
                } else {
                    entry.baseName
                }

                val shouldPauseForDuplicate = entry.duplicateExistingId != null && !entry.request.acceptDuplicateWarning
                val (status, pauseReason) = resolveInitialState(
                    enqueueMode = entry.request.enqueueMode,
                    shouldPauseForDuplicate = shouldPauseForDuplicate,
                    smartScheduleEnabled = appSettings.smartScheduleEnabled,
                    scheduleAllowedNow = scheduleAllowedNow
                )
                if (status == DownloadStatus.QUEUED) {
                    shouldWakeHost = true
                }

                val proxyMode = entry.request.proxyMode
                val normalizedProxyHost = entry.request.proxyHost
                    ?.let { NativeProxyController.normalizeProxyHost(it) }
                    ?.takeIf { it.isNotBlank() }
                val validCustomProxy = (proxyMode == PerLinkProxyMode.HTTP || proxyMode == PerLinkProxyMode.SOCKS5) &&
                        normalizedProxyHost != null &&
                        NativeProxyController.isValidHostAndPort(normalizedProxyHost, entry.request.proxyPort)
                val effectiveProxyMode = when {
                    proxyMode == PerLinkProxyMode.DIRECT -> PerLinkProxyMode.DIRECT
                    validCustomProxy -> proxyMode
                    else -> PerLinkProxyMode.DEFAULT
                }
                val safeProxyUser = if (validCustomProxy) {
                    entry.request.proxyUsername?.trim()?.take(256)?.takeIf { it.isNotBlank() }
                } else null
                val sealedProxyPass = if (validCustomProxy && safeProxyUser != null) {
                    nativeProxyController.sealPerLinkPassword(
                        aliasKey = "per-link-proxy-${now + orderIdx}",
                        rawPassword = entry.request.proxyPassword
                    )
                } else null

                val entity = DownloadEntity(
                    url = entry.normalizedUrl,
                    host = entry.host,
                    path = entry.path,
                    fileName = finalName,
                    category = entry.category,
                    status = status,
                    pauseReason = pauseReason,
                    priority = entry.request.priority,
                    allowInsecureHttp = entry.request.allowInsecureHttp,
                    connectionCount = appSettings.defaultConnectionsPerDownload,
                    expectedSha256 = entry.request.expectedSha256?.trim()?.takeIf { it.isNotBlank() },
                    destinationTreeUri = entry.request.destinationTreeUri ?: appSettings.defaultDestinationTreeUri,
                    isPrivate = entry.request.isPrivate,
                    createdAt = now + orderIdx,
                    queueOrder = baseQueueOrder + orderIdx,
                    proxyMode = effectiveProxyMode.name,
                    proxyHost = if (validCustomProxy) normalizedProxyHost else null,
                    proxyPort = if (validCustomProxy) entry.request.proxyPort else 0,
                    proxyUsername = safeProxyUser,
                    proxyPasswordBlob = sealedProxyPass,
                    originPageUrl = entry.request.originPageUrl?.trim()?.takeIf { it.isNotBlank() }
                )
                batchItems += DownloadRepository.BatchEnqueueItem(
                    entity = entity,
                    userAgent = entry.request.userAgent,
                    referer = entry.request.referer,
                    originHost = entry.host,
                    rawCookie = entry.request.cookieHeader
                )
            }

            val insertedIds = repository.enqueueBatch(
                items = batchItems,
                startImmediately = shouldWakeHost
            )

            orderedPrepared.forEachIndexed { idx, entry ->
                val newId = insertedIds[idx]
                val dupId = entry.duplicateExistingId
                outcomes[entry.originalIndex] = if (dupId != null && !entry.request.acceptDuplicateWarning) {
                    Outcome.DuplicateWarning(newId = newId, existingId = dupId)
                } else {
                    Outcome.Created(newId)
                }
            }

            requests.mapIndexed { idx, req ->
                req.url to (outcomes[idx] ?: Outcome.InvalidUrl)
            }
        }

    private fun resolveInitialState(
        enqueueMode: EnqueueMode,
        shouldPauseForDuplicate: Boolean,
        smartScheduleEnabled: Boolean,
        scheduleAllowedNow: Boolean
    ): Pair<DownloadStatus, PauseReason> = when {
        shouldPauseForDuplicate -> DownloadStatus.PAUSED to PauseReason.USER
        enqueueMode == EnqueueMode.ADD_PAUSED -> DownloadStatus.PAUSED to PauseReason.USER
        enqueueMode == EnqueueMode.SCHEDULE_QUEUE -> {
            DownloadStatus.PAUSED to PauseReason.SCHEDULE_WINDOW
        }
        smartScheduleEnabled && !scheduleAllowedNow -> {
            DownloadStatus.PAUSED to PauseReason.SCHEDULE_WINDOW
        }
        else -> DownloadStatus.QUEUED to PauseReason.NONE
    }
}
