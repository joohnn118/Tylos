package com.udm.download

import com.udm.common.AppDispatchers
import com.udm.common.DownloadStatus
import com.udm.data.DownloadDao
import com.udm.data.SettingsDataStore
import com.udm.network.CapabilityProber
import com.udm.network.ConnectivityObserver
import com.udm.network.NativeProxyController
import com.udm.network.SegmentedHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MetadataProbeQueue @Inject constructor(
    private val downloadDao: DownloadDao,
    private val prober: CapabilityProber,
    private val headerProvider: OriginScopedHeaderProvider,
    private val nativeProxyController: NativeProxyController,
    @SegmentedHttpClient private val baseClient: OkHttpClient,
    private val connectivity: ConnectivityObserver,
    private val settings: SettingsDataStore,
    dispatchers: AppDispatchers
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val semaphore = Semaphore(MAX_CONCURRENT_PROBES)
    private val inFlight = ConcurrentHashMap.newKeySet<Long>()

    fun enqueue(downloadIds: Collection<Long>) {
        if (downloadIds.isEmpty()) return
        for (id in downloadIds) {
            if (!inFlight.add(id)) continue
            scope.launch {
                try {
                    semaphore.withPermit {
                        probeSingle(id)
                        delay(PERMIT_PACING_MS)
                    }
                } finally {
                    inFlight.remove(id)
                }
            }
        }
    }

    private suspend fun probeSingle(downloadId: Long) {
        val entity = downloadDao.getById(downloadId) ?: return
        if (entity.totalBytes != null) return
        if (entity.status != DownloadStatus.PAUSED && entity.status != DownloadStatus.QUEUED) return
        if (entity.url.startsWith("magnet:", ignoreCase = true)) return
        if (HlsPlaylistParser.isHlsUrl(entity.url, entity.mimeType)) return

        val appSettings = settings.settings.first()
        nativeProxyController.configure(appSettings)
        val siteProfileWifiOnly = nativeProxyController.siteProfile(entity.host)?.wifiOnly == true
        if (!connectivity.isAllowedByPolicy(appSettings.wifiOnlyEnabled || siteProfileWifiOnly)) return

        val perLink = nativeProxyController.resolvePerLinkProxy(
            modeRaw = entity.proxyMode,
            host = entity.proxyHost,
            port = entity.proxyPort,
            username = entity.proxyUsername,
            passwordBlob = entity.proxyPasswordBlob
        )
        val clientOverride = nativeProxyController.clientFor(baseClient, perLink)
        val headers = headerProvider.headersFor(downloadId, entity.url)
        val size = prober.probeHeadLightweight(
            url = entity.url,
            allowInsecureHttp = entity.allowInsecureHttp,
            extraHeaders = headers,
            clientOverride = clientOverride
        )
        if (size != null && size > 0L) {
            downloadDao.applyLightweightHeadProbe(downloadId, size)
        }
    }

    private companion object {
        const val MAX_CONCURRENT_PROBES = 3
        const val PERMIT_PACING_MS = 100L
    }
}
