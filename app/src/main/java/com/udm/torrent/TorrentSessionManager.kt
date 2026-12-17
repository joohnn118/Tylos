package com.udm.torrent

import com.udm.common.AppDispatchers
import com.udm.common.RedactingLogger
import com.udm.data.AppSettings
import com.udm.data.TransientSecretStore
import com.udm.storage.StagingManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.FileErrorAlert
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.SaveResumeDataFailedAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

typealias TorrentLiveMap = Map<Long, TorrentLiveState>

@Singleton
class TorrentSessionManager @Inject constructor(
    private val staging: StagingManager,
    private val transientSecretStore: TransientSecretStore,
    private val dispatchers: AppDispatchers
) {
    companion object {
        private const val TAG = "TorrentSession"
        private const val BOOTSTRAP_NODES =
            "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401"
        private const val ENC_POLICY_FORCED = 0
        private const val ENC_POLICY_ENABLED = 1
        private const val ENC_POLICY_DISABLED = 2
        private const val MIXED_MODE_PREFER_TCP = 0
        private const val PROXY_TYPE_NONE = 0
        private const val PROXY_TYPE_SOCKS5 = 2
        private const val PROXY_TYPE_SOCKS5_PW = 3
        private const val PROXY_TYPE_HTTP = 4
        private const val PROXY_TYPE_HTTP_PW = 5
        private const val TURBO_CONNECTION_SPEED = 60
        private const val TURBO_CONNECT_BOOST = 60
        private const val TURBO_MAX_OUT_REQUEST_QUEUE = 1500
        private const val TURBO_MAX_IN_REQUEST_QUEUE = 1000
        private const val TURBO_PEER_CONNECT_TIMEOUT_SEC = 10
        private const val TURBO_REQUEST_TIMEOUT_SEC = 20

        private val CURATED_PUBLIC_TRACKERS = listOf(
            "https://tracker.tamersunion.org:443/announce",
            "https://tracker.loligirl.cn:443/announce",
            "https://tracker.gbitt.info:443/announce",
            "https://tracker.moeblog.cn:443/announce",
            "https://tracker.yemekyedim.com:443/announce",
            "https://tr.burnabyhighstar.com:443/announce",
            "https://tracker.renfei.net:443/announce",
            "http://tracker.opentrackr.org:1337/announce",
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker.tiny-vps.com:6969/announce"
        )
    }

    private val sessionLock = Any()
    private var _session: SessionManager? = null
    private val resumeTargets = ConcurrentHashMap<String, File>()
    private val resumeWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val errorMessages = ConcurrentHashMap<String, String>()
    private val finishSeedingRequests = ConcurrentHashMap.newKeySet<Long>()

    private val _liveStates = MutableStateFlow(emptyMap<Long, TorrentLiveState>())
    val liveStates: StateFlow<TorrentLiveMap> = _liveStates.asStateFlow()

    private val alertListener = object : AlertListener {
        override fun types(): IntArray = intArrayOf(
            AlertType.SAVE_RESUME_DATA.swig(),
            AlertType.SAVE_RESUME_DATA_FAILED.swig(),
            AlertType.METADATA_RECEIVED.swig(),
            AlertType.TORRENT_ERROR.swig(),
            AlertType.FILE_ERROR.swig()
        )

        override fun alert(alert: Alert<*>) {
            when (alert.type()) {
                AlertType.SAVE_RESUME_DATA -> {
                    val a = alert as? SaveResumeDataAlert ?: return
                    val hash = runCatching {
                        a.handle().infoHash().toHex().lowercase(Locale.US)
                    }.getOrNull() ?: return
                    val target = resumeTargets[hash]
                    var saved = false
                    if (target != null) {
                        saved = runCatching {
                            val buf = AddTorrentParams.writeResumeDataBuf(a.params())
                            target.parentFile?.mkdirs()
                            val tmp = File(target.parentFile, "${target.name}.tmp")
                            tmp.writeBytes(buf)
                            if (target.exists()) target.delete()
                            tmp.renameTo(target)
                            true
                        }.onFailure {
                            RedactingLogger.w(
                                TAG,
                                "Failed writing fastresume for $hash: ${it.javaClass.simpleName}"
                            )
                        }.getOrDefault(false)
                    }
                    resumeWaiters.remove(hash)?.complete(saved)
                }

                AlertType.SAVE_RESUME_DATA_FAILED -> {
                    val a = alert as? SaveResumeDataFailedAlert ?: return
                    val hash = runCatching {
                        a.handle().infoHash().toHex().lowercase(Locale.US)
                    }.getOrNull() ?: return
                    resumeWaiters.remove(hash)?.complete(false)
                }

                AlertType.METADATA_RECEIVED -> {
                    val a = alert as? MetadataReceivedAlert ?: return
                    val hash = runCatching {
                        a.handle().infoHash().toHex().lowercase(Locale.US)
                    }.getOrNull() ?: return
                    RedactingLogger.d(TAG, "Metadata received for $hash")
                }

                AlertType.TORRENT_ERROR -> {
                    val a = alert as? TorrentErrorAlert ?: return
                    val hash = runCatching {
                        a.handle().infoHash().toHex().lowercase(Locale.US)
                    }.getOrNull() ?: return
                    val msg =
                        runCatching { a.error().message }.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: "Torrent protocol error"
                    errorMessages[hash] = msg
                    RedactingLogger.w(TAG, "TorrentErrorAlert ($hash): $msg")
                }

                AlertType.FILE_ERROR -> {
                    val a = alert as? FileErrorAlert ?: return
                    val hash = runCatching {
                        a.handle().infoHash().toHex().lowercase(Locale.US)
                    }.getOrNull() ?: return
                    val msg =
                        runCatching { a.error().message }.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: "Torrent storage write error"
                    errorMessages[hash] = msg
                    RedactingLogger.w(TAG, "FileErrorAlert ($hash): $msg")
                }

                else -> Unit
            }
        }
    }

    @Volatile
    private var listenerAttached = false

    fun isRunning(): Boolean = synchronized(sessionLock) { _session?.isRunning == true }

    fun ensureStarted(appSettings: AppSettings) {
        synchronized(sessionLock) {
            val s = _session ?: SessionManager().also { _session = it }
            if (!listenerAttached) {
                s.addListener(alertListener)
                listenerAttached = true
            }
            if (!s.isRunning) {
                s.start()
                s.applySettings(buildSettingsPack(appSettings))
                RedactingLogger.d(TAG, "libtorrent4j SessionManager started")
            } else {
                s.applySettings(buildSettingsPack(appSettings))
            }
        }
    }

    fun applyGlobalSettings(appSettings: AppSettings) {
        synchronized(sessionLock) {
            val s = _session ?: return
            if (!s.isRunning) return
            runCatching {
                s.applySettings(buildSettingsPack(appSettings))
            }.onFailure {
                RedactingLogger.w(TAG, "applySettings failed: ${it.javaClass.simpleName}")
            }
        }
    }

    suspend fun fetchMagnetMetadata(
        magnetUri: String,
        appSettings: AppSettings,
        timeoutSeconds: Int = 35
    ): ByteArray? = withContext(dispatchers.io) {
        ensureStarted(appSettings)
        val s = synchronized(sessionLock) { _session } ?: return@withContext null
        val tempDir = staging.torrentTempDir()
        val enrichedMagnet = enrichMagnetWithTrackers(magnetUri)
        runCatching {
            s.fetchMagnet(enrichedMagnet, timeoutSeconds.coerceIn(10, 90), tempDir)
        }.onFailure {
            RedactingLogger.w(TAG, "fetchMagnet failed: ${it.javaClass.simpleName}")
        }.getOrNull()
    }

    fun startFromTorrentInfo(
        torrentInfo: TorrentInfo,
        saveDir: File,
        resumeFile: File,
        priorities: Array<Priority>?,
        sequential: Boolean,
        appSettings: AppSettings
    ): TorrentHandle? {
        ensureStarted(appSettings)
        val hash = torrentInfo.infoHash().toHex().lowercase(Locale.US)
        errorMessages.remove(hash)
        resumeTargets[hash] = resumeFile

        val existing = findHandle(hash)
        if (existing != null && existing.isValid) {
            if (priorities != null) {
                runCatching { existing.prioritizeFiles(priorities) }
            }
            setSequentialDownload(existing, sequential)
            runCatching { existing.resume() }
            return existing
        }

        val flags = if (sequential) TorrentFlags.SEQUENTIAL_DOWNLOAD else torrent_flags_t()
        val validResume = resumeFile.takeIf { it.exists() && it.length() > 0L }
        saveDir.mkdirs()

        return synchronized(sessionLock) {
            val s = _session ?: return null
            runCatching {
                s.download(torrentInfo, saveDir, validResume, priorities, null, flags)
            }.onFailure {
                RedactingLogger.e(
                    TAG,
                    "session.download(TorrentInfo) failed: ${it.javaClass.simpleName}"
                )
            }
            val handle = runCatching { s.find(torrentInfo.infoHash()) }
                .getOrNull()
                ?.takeIf { it.isValid }
                ?: findHandleLocked(hash)
            if (handle != null && handle.isValid) {
                if (!runCatching { torrentInfo.isPrivate }.getOrDefault(false)) {
                    injectPublicTrackersLocked(handle)
                }
                runCatching { handle.resume() }
                runCatching { handle.forceReannounce() }
            }
            handle
        }
    }

    fun startFromMagnet(
        magnetUri: String,
        expectedHashHex: String,
        saveDir: File,
        resumeFile: File,
        sequential: Boolean,
        appSettings: AppSettings
    ): TorrentHandle? {
        ensureStarted(appSettings)
        val hash = expectedHashHex.lowercase(Locale.US)
        errorMessages.remove(hash)
        resumeTargets[hash] = resumeFile

        val existing = findHandle(hash)
        if (existing != null && existing.isValid) {
            setSequentialDownload(existing, sequential)
            runCatching { existing.resume() }
            return existing
        }

        val flags = if (sequential) TorrentFlags.SEQUENTIAL_DOWNLOAD else torrent_flags_t()
        val enrichedMagnet = enrichMagnetWithTrackers(magnetUri)
        saveDir.mkdirs()

        return synchronized(sessionLock) {
            val s = _session ?: return null
            runCatching {
                s.download(enrichedMagnet, saveDir, flags)
            }.onFailure {
                RedactingLogger.e(
                    TAG,
                    "session.download(magnet) failed: ${it.javaClass.simpleName}"
                )
            }
            val handle = findHandleLocked(hash)
            if (handle != null && handle.isValid) {
                injectPublicTrackersLocked(handle)
                runCatching { handle.resume() }
                runCatching { handle.forceReannounce() }
            }
            handle
        }
    }
    fun findHandle(infoHashHex: String): TorrentHandle? = synchronized(sessionLock) {
        findHandleLocked(infoHashHex)
    }

    private fun findHandleLocked(infoHashHex: String): TorrentHandle? {
        val s = _session ?: return null
        if (!s.isRunning) return null
        val clean = infoHashHex.trim().lowercase(Locale.US)
        if (clean.length != 40) return null
        return runCatching {
            val torrents = s.swig().get_torrents()
            var matchedSha1: Sha1Hash? = null
            for (raw in torrents) {
                val temp = TorrentHandle(raw)
                if (temp.isValid) {
                    val sha1 = temp.infoHash()
                    if (sha1.toHex().equals(clean, ignoreCase = true)) {
                        matchedSha1 = sha1
                        break
                    }
                }
            }
            if (matchedSha1 == null || torrents.isEmpty()) {
                null
            } else {
                val owned = s.find(matchedSha1)
                if (owned != null && owned.isValid) owned else null
            }
        }.getOrNull()
    }

    fun setSequentialDownload(handle: TorrentHandle, enabled: Boolean) {
        synchronized(sessionLock) {
            val s = _session ?: return
            if (!s.isRunning || !handle.isValid) return
            runCatching {
                if (enabled) {
                    handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                } else {
                    handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                }
            }
        }
    }
    fun applyPerTorrentLimits(handle: TorrentHandle, downloadLimitBytes: Long, uploadLimitBytes: Long) {
        synchronized(sessionLock) {
            val s = _session ?: return
            if (!s.isRunning || !handle.isValid) return
            runCatching {
                val dl = downloadLimitBytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                val ul = uploadLimitBytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                handle.setDownloadLimit(dl)
                handle.setUploadLimit(ul)
            }
        }
    }
    fun applyPriorities(infoHashHex: String, priorities: Array<Priority>): Boolean {
        val handle = findHandle(infoHashHex) ?: return false
        return runCatching {
            handle.prioritizeFiles(priorities)
            true
        }.getOrDefault(false)
    }

    fun triggerSaveResumeData(infoHashHex: String, resumeFile: File) {
        val hash = infoHashHex.lowercase(Locale.US)
        val handle = findHandle(hash) ?: return
        resumeTargets[hash] = resumeFile
        runCatching {
            if (handle.isValid && handle.needSaveResumeData()) {
                handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            }
        }
    }

    suspend fun pauseAndSaveResume(infoHashHex: String, resumeFile: File) {
        val hash = infoHashHex.lowercase(Locale.US)
        val handle = findHandle(hash) ?: return
        resumeTargets[hash] = resumeFile
        val waiter = CompletableDeferred<Boolean>()
        resumeWaiters[hash] = waiter

        runCatching {
            handle.pause()
            if (handle.isValid) {
                handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            } else {
                waiter.complete(false)
            }
        }.onFailure {
            waiter.complete(false)
        }

        withTimeoutOrNull(2_000L) { waiter.await() }
        resumeWaiters.remove(hash)
        removeHandle(hash)
    }
    fun removeHandle(infoHashHex: String) {
        val hash = infoHashHex.lowercase(Locale.US)
        synchronized(sessionLock) {
            val s = _session
            val handle = if (s != null) findHandleLocked(hash) else null
            if (s != null && handle != null && handle.isValid) {
                runCatching { s.remove(handle) }
            }
        }
        resumeTargets.remove(hash)

        resumeWaiters.remove(hash)?.complete(false)
        errorMessages.remove(hash)
    }

    fun consumeErrorMessage(infoHashHex: String): String? =
        errorMessages.remove(infoHashHex.lowercase(Locale.US))

    fun requestFinishSeeding(downloadId: Long) {
        finishSeedingRequests.add(downloadId)
    }

    fun consumeFinishSeedingRequest(downloadId: Long): Boolean =
        finishSeedingRequests.remove(downloadId)

    fun clearFinishSeedingRequest(downloadId: Long) {
        finishSeedingRequests.remove(downloadId)
    }

    fun publishLiveState(state: TorrentLiveState) {
        _liveStates.update { current -> current + (state.downloadId to state) }
    }

    fun clearLiveState(downloadId: Long) {
        _liveStates.update { current -> current - downloadId }
    }
    fun stopSessionIfIdle() {
        synchronized(sessionLock) {
            val s = _session ?: return
            if (!s.isRunning) {
                _session = null
                listenerAttached = false
                return
            }
            val hasTorrents = runCatching {
                !s.swig().get_torrents().isEmpty()
            }.getOrDefault(false)
            if (!hasTorrents && _liveStates.value.isEmpty()) {
                runCatching { s.stop() }
                _session = null
                listenerAttached = false
                RedactingLogger.d(TAG, "SessionManager stopped (idle)")
            }
        }
    }
    private fun buildSettingsPack(appSettings: AppSettings): SettingsPack {
        val sp = SettingsPack()

        val effectiveDownloadLimit = when {
            appSettings.torrentDownloadSpeedLimitBytesPerSec > 0L -> appSettings.torrentDownloadSpeedLimitBytesPerSec
            appSettings.globalSpeedLimitBytesPerSec > 0L -> appSettings.globalSpeedLimitBytesPerSec
            else -> 0L
        }
        val dlInt = effectiveDownloadLimit.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val ulInt = appSettings.torrentUploadSpeedLimitBytesPerSec.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

        sp.downloadRateLimit(dlInt)
        sp.uploadRateLimit(ulInt)
        sp.setEnableDht(true)

        runCatching {
            sp.setInteger(
                settings_pack.int_types.connections_limit.swigValue(),
                appSettings.torrentMaxConnections.coerceIn(20, 300)
            )
            sp.setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:0,[::]:0")
            sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
            sp.setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), BOOTSTRAP_NODES)
            val encCode = when (TorrentEncryptionMode.fromRaw(appSettings.torrentEncryptionMode)) {
                TorrentEncryptionMode.FORCE -> ENC_POLICY_FORCED
                TorrentEncryptionMode.PREFER -> ENC_POLICY_ENABLED
                TorrentEncryptionMode.DISABLED -> ENC_POLICY_DISABLED
            }
            sp.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), encCode)
            sp.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), encCode)
        }.onFailure {
            RedactingLogger.w(TAG, "Optional SettingsPack field skipped: ${it.javaClass.simpleName}")
        }

        runCatching {
            sp.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), MIXED_MODE_PREFER_TCP)
            sp.setInteger(settings_pack.int_types.connection_speed.swigValue(), TURBO_CONNECTION_SPEED)
            sp.setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), TURBO_CONNECT_BOOST)
            sp.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), TURBO_MAX_OUT_REQUEST_QUEUE)
            sp.setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), TURBO_MAX_IN_REQUEST_QUEUE)
            sp.setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), TURBO_PEER_CONNECT_TIMEOUT_SEC)
            sp.setInteger(settings_pack.int_types.request_timeout.swigValue(), TURBO_REQUEST_TIMEOUT_SEC)
            sp.setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true)
        }.onFailure {
            RedactingLogger.w(TAG, "Turbo SettingsPack tuning skipped: ${it.javaClass.simpleName}")
        }

        runCatching {
            val mode = appSettings.nativeProxyMode.uppercase(Locale.US)
            val host = appSettings.nativeProxyHost.trim()
            val port = appSettings.nativeProxyPort
            val hasValidEndpoint = (mode == "SOCKS5" || mode == "HTTP") &&
                    host.isNotBlank() && port in 1..65535
            if (hasValidEndpoint) {
                val username = appSettings.nativeProxyUsername.trim()
                val password = appSettings.nativeProxySecretBlob
                    ?.takeIf { it.isNotBlank() }
                    ?.let { blob ->
                        runCatching {
                            transientSecretStore.unseal(
                                android.util.Base64.decode(blob, android.util.Base64.NO_WRAP)
                            )
                        }.getOrNull()
                    }
                    .orEmpty()
                val hasAuth = username.isNotBlank()
                val proxyType = when (mode) {
                    "SOCKS5" -> if (hasAuth) PROXY_TYPE_SOCKS5_PW else PROXY_TYPE_SOCKS5
                    "HTTP" -> if (hasAuth) PROXY_TYPE_HTTP_PW else PROXY_TYPE_HTTP
                    else -> PROXY_TYPE_NONE
                }
                sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), proxyType)
                sp.setString(settings_pack.string_types.proxy_hostname.swigValue(), host)
                sp.setInteger(settings_pack.int_types.proxy_port.swigValue(), port)
                sp.setString(settings_pack.string_types.proxy_username.swigValue(), if (hasAuth) username else "")
                sp.setString(settings_pack.string_types.proxy_password.swigValue(), if (hasAuth) password else "")
                sp.setBoolean(settings_pack.bool_types.proxy_hostnames.swigValue(), true)
                sp.setBoolean(settings_pack.bool_types.proxy_peer_connections.swigValue(), true)
                sp.setBoolean(settings_pack.bool_types.proxy_tracker_connections.swigValue(), true)
            } else {
                sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), PROXY_TYPE_NONE)
                sp.setString(settings_pack.string_types.proxy_hostname.swigValue(), "")
                sp.setInteger(settings_pack.int_types.proxy_port.swigValue(), 0)
                sp.setString(settings_pack.string_types.proxy_username.swigValue(), "")
                sp.setString(settings_pack.string_types.proxy_password.swigValue(), "")
            }
        }.onFailure {
            RedactingLogger.w(TAG, "Proxy SettingsPack tuning skipped: ${it.javaClass.simpleName}")
        }

        return sp
    }
    private fun enrichMagnetWithTrackers(magnetUri: String): String {
        val trimmed = magnetUri.trim()
        if (!trimmed.startsWith("magnet:?", ignoreCase = true)) return magnetUri
        val lowerExisting = trimmed.lowercase(Locale.US)
        val sb = StringBuilder(trimmed)
        for (tracker in CURATED_PUBLIC_TRACKERS) {
            val encoded = runCatching { URLEncoder.encode(tracker, "UTF-8") }.getOrNull() ?: continue
            if (!lowerExisting.contains(encoded.lowercase(Locale.US)) &&
                !lowerExisting.contains(tracker.lowercase(Locale.US))
            ) {
                sb.append("&tr=").append(encoded)
            }
        }
        return sb.toString()
    }
    private fun injectPublicTrackersLocked(handle: TorrentHandle) {
        val s = _session ?: return
        if (!s.isRunning || !handle.isValid) return
        val isPrivate = runCatching { handle.torrentFile()?.isPrivate }.getOrNull() == true
        if (isPrivate) return
        runCatching {
            val existing = handle.trackers()
                .map { it.url().trim().lowercase(Locale.US) }
                .toHashSet()
            for (tracker in CURATED_PUBLIC_TRACKERS) {
                if (tracker.lowercase(Locale.US) !in existing) {
                    handle.addTracker(AnnounceEntry(tracker))
                }
            }
        }.onFailure {
            RedactingLogger.w(TAG, "Tracker injection skipped: ${it.javaClass.simpleName}")
        }
    }
}