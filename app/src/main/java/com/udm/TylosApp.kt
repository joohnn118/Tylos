package com.udm

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.webkit.WebView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.udm.data.SettingsDataStore
import com.udm.download.AppTaskRegistry
import com.udm.download.MaintenanceWorker
import com.udm.download.SmartScheduleController
import com.udm.download.TransferHostLauncherImpl
import com.udm.network.NativeProxyController
import com.udm.network.WebViewProxyBridge
import com.udm.ui.FloatingSpeedOverlayController
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltAndroidApp
class TylosApp : Application() {

    @Inject
    lateinit var hostLauncher: Lazy<TransferHostLauncherImpl>

    @Inject
    lateinit var floatingSpeedOverlayController: Lazy<FloatingSpeedOverlayController>

    @Inject
    lateinit var smartScheduleController: Lazy<SmartScheduleController>

    @Inject
    lateinit var settingsDataStore: Lazy<SettingsDataStore>

    @Inject
    lateinit var nativeProxyController: Lazy<NativeProxyController>

    @Inject
    lateinit var webViewProxyBridge: Lazy<WebViewProxyBridge>

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        if (isPrivateBrowserProcess()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { WebView.setDataDirectorySuffix("private_browser") }
            }
            return
        }
        applyInitialDefaultLocale()

        registerActivityLifecycleCallbacks(AppTaskRegistry)
        AppTaskRegistry.onForegroundStarted = {
            if (AppTaskRegistry.consumeNeedsOverlayRestart()) {
                appScope.launch {
                    floatingSpeedOverlayController.get().start()
                }
            }
        }

        appScope.launch {
            settingsDataStore.get().settings
                .distinctUntilChanged { old, new ->
                    old.nativeProxyMode == new.nativeProxyMode &&
                            old.nativeProxyHost == new.nativeProxyHost &&
                            old.nativeProxyPort == new.nativeProxyPort &&
                            old.nativeProxyUsername == new.nativeProxyUsername &&
                            old.nativeProxySecretBlob == new.nativeProxySecretBlob &&
                            old.nativeProxyApplyToBrowser == new.nativeProxyApplyToBrowser &&
                            old.siteProfilesJson == new.siteProfilesJson
                }
                .collect { stored ->
                    val controller = nativeProxyController.get()
                    controller.configure(stored)
                    webViewProxyBridge.get().apply(controller.snapshot())
                }
        }

        appScope.launch {
            MaintenanceWorker.enqueuePeriodic(this@TylosApp)
            smartScheduleController.get().rescheduleAllAsync()
            floatingSpeedOverlayController.get().start()
        }
    }

    private fun applyInitialDefaultLocale() {
        val prefs = getSharedPreferences("tylos_boot_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("default_en_applied", false)) {
            prefs.edit().putBoolean("default_en_applied", true).apply()
            if (AppCompatDelegate.getApplicationLocales().isEmpty) {
                AppCompatDelegate.setApplicationLocales(
                    LocaleListCompat.forLanguageTags("en")
                )
            }
        }
    }

    fun isPrivateBrowserProcess(): Boolean {
        val processName = currentProcessName() ?: return false
        return processName.endsWith(":private_browser")
    }

    private fun currentProcessName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return getProcessName()
        }
        val pid = Process.myPid()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val fromAm = am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
        if (!fromAm.isNullOrBlank()) return fromAm

        return runCatching {
            File("/proc/self/cmdline").readText(Charsets.UTF_8).trim('\u0000', ' ', '\n')
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
