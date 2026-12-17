package com.udm

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.udm.capture.ClipboardObserver
import com.udm.capture.ShareIntentParser
import com.udm.common.ThemeMode
import com.udm.data.SettingsDataStore
import com.udm.ui.TylosAppRoot
import com.udm.ui.UdmActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : UdmActivity() {

    companion object {
        private const val KEY_SHARE_CONSUMED = "tylos_share_intent_consumed"
    }

    @Inject lateinit var clipboardObserver: ClipboardObserver
    @Inject lateinit var settingsDataStore: SettingsDataStore

    private val incomingShareState = mutableStateOf<ShareIntentParser.Payload?>(null)
    private var shareIntentConsumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        lifecycle.addObserver(clipboardObserver)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                settingsDataStore.settings
                    .map { it.clipboardMonitorEnabled }
                    .distinctUntilChanged()
                    .collect { clipboardObserver.setEnabled(it) }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                settingsDataStore.settings
                    .map { it.themeMode }
                    .distinctUntilChanged()
                    .collect { mode ->
                        val desiredNightMode = when (mode) {
                            ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                            ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
                            ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        }
                        if (AppCompatDelegate.getDefaultNightMode() != desiredNightMode) {
                            AppCompatDelegate.setDefaultNightMode(desiredNightMode)
                        }
                    }
            }
        }


        shareIntentConsumed = savedInstanceState?.getBoolean(KEY_SHARE_CONSUMED, false) == true
        if (!shareIntentConsumed) {
            handleIncomingIntent(intent)
        }

        setContent {
            TylosAppRoot(
                sharedPayload = incomingShareState.value,
                onConsumeSharedPayload = {
                    shareIntentConsumed = true
                    incomingShareState.value = null
                    intent?.action = null
                }
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_SHARE_CONSUMED, shareIntentConsumed)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        shareIntentConsumed = false
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val payload = ShareIntentParser.parse(intent)
        if (payload.urls.isNotEmpty() || payload.torrentFileUris.isNotEmpty()) {
            incomingShareState.value = payload
        }
    }
}
