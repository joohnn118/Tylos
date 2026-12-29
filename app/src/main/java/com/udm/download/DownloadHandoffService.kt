package com.udm.download

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.udm.common.AppDispatchers
import com.udm.common.RedactingLogger
import com.udm.data.SettingsDataStore
import com.udm.network.NativeProxyController
import com.udm.network.ProxySnapshot
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.coroutines.resume

@AndroidEntryPoint
class DownloadHandoffService : Service() {

    @Inject lateinit var addDownloadUseCase: AddDownloadUseCase
    @Inject lateinit var settingsDataStore: SettingsDataStore
    @Inject lateinit var nativeProxyController: NativeProxyController
    @Inject lateinit var dispatchers: AppDispatchers

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_HANDOFF_DOWNLOAD -> handleDownloadHandoff(msg)
                MSG_FETCH_PROXY_SNAPSHOT -> handleFetchProxySnapshot(msg)
                else -> super.handleMessage(msg)
            }
        }
    }

    private fun handleDownloadHandoff(msg: Message) {
        val data = msg.data ?: return
        data.classLoader = DownloadHandoffService::class.java.classLoader
        val replyTo = msg.replyTo

        val url = data.getString(KEY_URL).orEmpty()
        val fileName = data.getString(KEY_FILE_NAME)
        val userAgent = data.getString(KEY_USER_AGENT)
        val referer = data.getString(KEY_REFERER)
        val cookie = data.getString(KEY_COOKIE)
        val destinationTreeUri = data.getString(KEY_DESTINATION_TREE_URI)
        val allowHttp = data.getBoolean(KEY_ALLOW_INSECURE_HTTP, false)
        val isPrivate = data.getBoolean(KEY_IS_PRIVATE, true)
        val refreshDownloadId = data.getLong(KEY_REFRESH_DOWNLOAD_ID, -1L)
        val originPageUrl = if (isPrivate) null else data.getString(KEY_ORIGIN_PAGE_URL)

        serviceScope.launch(dispatchers.io) {
            val replyBundle = runCatching {
                val request = AddDownloadUseCase.Request(
                    url = url,
                    suggestedName = fileName,
                    allowInsecureHttp = allowHttp,
                    destinationTreeUri = destinationTreeUri,
                    userAgent = userAgent,
                    referer = referer,
                    cookieHeader = cookie,
                    isPrivate = isPrivate,
                    originPageUrl = originPageUrl
                )
                val outcome = if (refreshDownloadId > 0L) {
                    addDownloadUseCase.refreshExpiredDownload(refreshDownloadId, request)
                } else {
                    addDownloadUseCase.add(request)
                }

                Bundle().apply {
                    when (outcome) {
                        is AddDownloadUseCase.Outcome.Created -> {
                            putBoolean(KEY_SUCCESS, true)
                            putLong(KEY_DOWNLOAD_ID, outcome.id)
                            putBoolean(KEY_IS_DUPLICATE, false)
                        }
                        is AddDownloadUseCase.Outcome.DuplicateWarning -> {
                            putBoolean(KEY_SUCCESS, true)
                            putLong(KEY_DOWNLOAD_ID, outcome.newId)
                            putBoolean(KEY_IS_DUPLICATE, true)
                            putLong(KEY_EXISTING_DOWNLOAD_ID, outcome.existingId)
                        }
                        AddDownloadUseCase.Outcome.InvalidUrl -> {
                            putBoolean(KEY_SUCCESS, false)
                            putString(KEY_ERROR_CODE, "invalid_url")
                        }
                        AddDownloadUseCase.Outcome.InsecureHttpRefused -> {
                            putBoolean(KEY_SUCCESS, false)
                            putString(KEY_ERROR_CODE, "insecure_http")
                        }
                    }
                }
            }.getOrElse { err ->
                RedactingLogger.e(TAG, "Handoff execution failed: ${err.javaClass.simpleName}")
                Bundle().apply {
                    putBoolean(KEY_SUCCESS, false)
                    putString(KEY_ERROR_CODE, "internal_error")
                }
            }

            runCatching {
                replyTo?.send(Message.obtain(null, MSG_HANDOFF_RESULT).apply {
                    this.data = replyBundle
                })
            }.onFailure {
                RedactingLogger.w(TAG, "Failed to send IPC reply: ${it.javaClass.simpleName}")
            }
        }
    }

    private fun handleFetchProxySnapshot(msg: Message) {
        val replyTo = msg.replyTo ?: return
        serviceScope.launch(dispatchers.io) {
            val replyBundle = runCatching {
                val stored = settingsDataStore.settings.first()
                nativeProxyController.configure(stored)
                val snap = nativeProxyController.snapshot()
                Bundle().apply {
                    putBoolean(KEY_SUCCESS, true)
                    putString(KEY_PROXY_MODE, snap.config.mode.name)
                    putString(KEY_PROXY_HOST, snap.config.host)
                    putInt(KEY_PROXY_PORT, snap.config.port)
                    putString(KEY_PROXY_USERNAME, snap.config.username)
                    putString(KEY_PROXY_PASSWORD, snap.config.password)
                    putStringArrayList(KEY_PROXY_BYPASS_HOSTS, ArrayList(snap.bypassHosts))
                    putBoolean(KEY_PROXY_APPLY_BROWSER, snap.applyToBrowser)
                    putLong(KEY_PROXY_GENERATION, snap.generation)
                }
            }.getOrElse { err ->
                RedactingLogger.e(TAG, "Proxy snapshot IPC failed: ${err.javaClass.simpleName}")
                Bundle().apply {
                    putBoolean(KEY_SUCCESS, false)
                }
            }

            runCatching {
                replyTo.send(Message.obtain(null, MSG_PROXY_SNAPSHOT_RESULT).apply {
                    this.data = replyBundle
                })
            }.onFailure {
                RedactingLogger.w(TAG, "Failed to send proxy snapshot reply: ${it.javaClass.simpleName}")
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != ACTION_HANDOFF) return null
        return messenger.binder
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "HandoffService"
        const val ACTION_HANDOFF = "com.udm.action.DOWNLOAD_HANDOFF"
        const val MSG_HANDOFF_DOWNLOAD = 1
        const val MSG_HANDOFF_RESULT = 2
        const val MSG_FETCH_PROXY_SNAPSHOT = 3
        const val MSG_PROXY_SNAPSHOT_RESULT = 4

        const val KEY_URL = "url"
        const val KEY_FILE_NAME = "file_name"
        const val KEY_USER_AGENT = "user_agent"
        const val KEY_REFERER = "referer"
        const val KEY_COOKIE = "cookie"
        const val KEY_DESTINATION_TREE_URI = "destination_tree_uri"
        const val KEY_ALLOW_INSECURE_HTTP = "allow_insecure_http"
        const val KEY_IS_PRIVATE = "is_private"
        const val KEY_REFRESH_DOWNLOAD_ID = "refresh_download_id"
        const val KEY_ORIGIN_PAGE_URL = "origin_page_url"
        const val KEY_SUCCESS = "success"
        const val KEY_DOWNLOAD_ID = "download_id"
        const val KEY_IS_DUPLICATE = "is_duplicate"
        const val KEY_EXISTING_DOWNLOAD_ID = "existing_download_id"
        const val KEY_ERROR_CODE = "error_code"

        const val KEY_PROXY_MODE = "proxy_mode"
        const val KEY_PROXY_HOST = "proxy_host"
        const val KEY_PROXY_PORT = "proxy_port"
        const val KEY_PROXY_USERNAME = "proxy_username"
        const val KEY_PROXY_PASSWORD = "proxy_password"
        const val KEY_PROXY_BYPASS_HOSTS = "proxy_bypass_hosts"
        const val KEY_PROXY_APPLY_BROWSER = "proxy_apply_browser"
        const val KEY_PROXY_GENERATION = "proxy_generation"
    }
}

object DownloadHandoffClient {
    data class HandoffResult(
        val success: Boolean,
        val downloadId: Long = -1L,
        val errorCode: String? = null,
        val isDuplicate: Boolean = false,
        val existingDownloadId: Long = -1L
    )

    suspend fun sendDownload(
        context: Context,
        url: String,
        fileName: String?,
        userAgent: String?,
        referer: String?,
        cookie: String?,
        destinationTreeUri: String?,
        allowInsecureHttp: Boolean,
        isPrivate: Boolean = true,
        refreshDownloadId: Long = -1L
    ): HandoffResult = withTimeoutOrNull(15_000L) {
        suspendCancellableCoroutine { cont ->
            val appCtx = context.applicationContext
            val shouldUnbind = AtomicBoolean(true)

            val connection = object : ServiceConnection {
                private fun unbindSafely() {
                    if (shouldUnbind.compareAndSet(true, false)) {
                        runCatching { appCtx.unbindService(this) }
                    }
                }

                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service == null) {
                        unbindSafely()
                        if (cont.isActive) {
                            cont.resume(HandoffResult(false, errorCode = "ipc_null_binder"))
                        }
                        return
                    }
                    val remote = Messenger(service)
                    val replyHandler = object : Handler(Looper.getMainLooper()) {
                        override fun handleMessage(msg: Message) {
                            if (msg.what == DownloadHandoffService.MSG_HANDOFF_RESULT) {
                                val data = msg.data
                                data?.classLoader = DownloadHandoffService::class.java.classLoader
                                val ok = data?.getBoolean(DownloadHandoffService.KEY_SUCCESS, false) == true
                                val id = data?.getLong(DownloadHandoffService.KEY_DOWNLOAD_ID, -1L) ?: -1L
                                val err = data?.getString(DownloadHandoffService.KEY_ERROR_CODE)
                                val isDup = data?.getBoolean(DownloadHandoffService.KEY_IS_DUPLICATE, false) == true
                                val existingId = data?.getLong(DownloadHandoffService.KEY_EXISTING_DOWNLOAD_ID, -1L) ?: -1L
                                unbindSafely()
                                if (cont.isActive) {
                                    cont.resume(HandoffResult(ok, id, err, isDup, existingId))
                                }
                            }
                        }
                    }

                    val message = Message.obtain(null, DownloadHandoffService.MSG_HANDOFF_DOWNLOAD).apply {
                        replyTo = Messenger(replyHandler)
                        data = Bundle().apply {
                            putString(DownloadHandoffService.KEY_URL, url)
                            putString(DownloadHandoffService.KEY_FILE_NAME, fileName)
                            putString(DownloadHandoffService.KEY_USER_AGENT, userAgent)
                            putString(DownloadHandoffService.KEY_REFERER, referer)
                            putString(DownloadHandoffService.KEY_COOKIE, cookie)
                            putString(DownloadHandoffService.KEY_DESTINATION_TREE_URI, destinationTreeUri)
                            putBoolean(DownloadHandoffService.KEY_ALLOW_INSECURE_HTTP, allowInsecureHttp)
                            putBoolean(DownloadHandoffService.KEY_IS_PRIVATE, isPrivate)
                            putLong(DownloadHandoffService.KEY_REFRESH_DOWNLOAD_ID, refreshDownloadId)
                        }
                    }

                    runCatching {
                        remote.send(message)
                    }.onFailure {
                        unbindSafely()
                        if (cont.isActive) {
                            cont.resume(HandoffResult(false, errorCode = "ipc_send_failed"))
                        }
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    unbindSafely()
                    if (cont.isActive) {
                        cont.resume(HandoffResult(false, errorCode = "ipc_disconnected"))
                    }
                }

                override fun onBindingDied(name: ComponentName?) {
                    unbindSafely()
                    if (cont.isActive) {
                        cont.resume(HandoffResult(false, errorCode = "ipc_binding_died"))
                    }
                }

                override fun onNullBinding(name: ComponentName?) {
                    unbindSafely()
                    if (cont.isActive) {
                        cont.resume(HandoffResult(false, errorCode = "ipc_null_binding"))
                    }
                }
            }

            val intent = Intent(DownloadHandoffService.ACTION_HANDOFF).apply {
                setPackage(appCtx.packageName)
            }

            val didBind = runCatching {
                appCtx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)

            if (!didBind) {
                shouldUnbind.set(false)
                if (cont.isActive) {
                    cont.resume(HandoffResult(false, errorCode = "ipc_bind_failed"))
                }
                return@suspendCancellableCoroutine
            }

            cont.invokeOnCancellation {
                if (shouldUnbind.compareAndSet(true, false)) {
                    runCatching { appCtx.unbindService(connection) }
                }
            }
        }
    } ?: HandoffResult(false, errorCode = "ipc_timeout")

    suspend fun fetchProxySnapshot(context: Context): ProxySnapshot? = withTimeoutOrNull(4_000L) {
        suspendCancellableCoroutine { cont ->
            val appCtx = context.applicationContext
            val shouldUnbind = AtomicBoolean(true)

            val connection = object : ServiceConnection {
                private fun unbindSafely() {
                    if (shouldUnbind.compareAndSet(true, false)) {
                        runCatching { appCtx.unbindService(this) }
                    }
                }

                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service == null) {
                        unbindSafely()
                        if (cont.isActive) cont.resume(null)
                        return
                    }
                    val remote = Messenger(service)
                    val replyHandler = object : Handler(Looper.getMainLooper()) {
                        override fun handleMessage(msg: Message) {
                            if (msg.what == DownloadHandoffService.MSG_PROXY_SNAPSHOT_RESULT) {
                                val data = msg.data
                                data?.classLoader = DownloadHandoffService::class.java.classLoader
                                val ok = data?.getBoolean(DownloadHandoffService.KEY_SUCCESS, false) == true
                                val snapshot = if (ok && data != null) {
                                    val modeName = data.getString(DownloadHandoffService.KEY_PROXY_MODE).orEmpty()
                                    val mode = runCatching { NativeProxyController.Mode.valueOf(modeName) }
                                        .getOrDefault(NativeProxyController.Mode.OFF)
                                    val host = data.getString(DownloadHandoffService.KEY_PROXY_HOST).orEmpty()
                                    val port = data.getInt(DownloadHandoffService.KEY_PROXY_PORT, 0)
                                    val username = data.getString(DownloadHandoffService.KEY_PROXY_USERNAME)
                                    val password = data.getString(DownloadHandoffService.KEY_PROXY_PASSWORD)
                                    val bypassHosts = data.getStringArrayList(DownloadHandoffService.KEY_PROXY_BYPASS_HOSTS)
                                        ?.toList()
                                        .orEmpty()
                                    val applyToBrowser = data.getBoolean(DownloadHandoffService.KEY_PROXY_APPLY_BROWSER, true)
                                    val generation = data.getLong(DownloadHandoffService.KEY_PROXY_GENERATION, 0L)
                                    ProxySnapshot(
                                        config = NativeProxyController.Config(
                                            mode = mode,
                                            host = host,
                                            port = port,
                                            username = username,
                                            password = password
                                        ),
                                        bypassHosts = bypassHosts,
                                        applyToBrowser = applyToBrowser,
                                        generation = generation
                                    )
                                } else {
                                    null
                                }
                                unbindSafely()
                                if (cont.isActive) cont.resume(snapshot)
                            }
                        }
                    }

                    val message = Message.obtain(null, DownloadHandoffService.MSG_FETCH_PROXY_SNAPSHOT).apply {
                        replyTo = Messenger(replyHandler)
                    }
                    runCatching {
                        remote.send(message)
                    }.onFailure {
                        unbindSafely()
                        if (cont.isActive) cont.resume(null)
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    unbindSafely()
                    if (cont.isActive) cont.resume(null)
                }

                override fun onBindingDied(name: ComponentName?) {
                    unbindSafely()
                    if (cont.isActive) cont.resume(null)
                }

                override fun onNullBinding(name: ComponentName?) {
                    unbindSafely()
                    if (cont.isActive) cont.resume(null)
                }
            }

            val intent = Intent(DownloadHandoffService.ACTION_HANDOFF).apply {
                setPackage(appCtx.packageName)
            }

            val didBind = runCatching {
                appCtx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)

            if (!didBind) {
                shouldUnbind.set(false)
                if (cont.isActive) cont.resume(null)
                return@suspendCancellableCoroutine
            }

            cont.invokeOnCancellation {
                if (shouldUnbind.compareAndSet(true, false)) {
                    runCatching { appCtx.unbindService(connection) }
                }
            }
        }
    }
}
