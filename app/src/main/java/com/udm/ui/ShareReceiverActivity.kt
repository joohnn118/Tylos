package com.udm.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.udm.R
import com.udm.capture.ShareIntentParser
import com.udm.designsystem.TylosTheme
import com.udm.torrent.MagnetUriParser
import com.udm.torrent.TorrentPreviewSheet
import com.udm.torrent.TorrentSheetMode
import com.udm.torrent.TorrentUiEvent
import com.udm.torrent.TorrentViewModel
import dagger.hilt.android.AndroidEntryPoint

private sealed interface ShareSheetMode {
    data object Idle : ShareSheetMode
    data class Single(val url: String, val suggestedName: String) : ShareSheetMode
    data class Bulk(val rawText: String) : ShareSheetMode
    data object Torrent : ShareSheetMode
    data object Finishing : ShareSheetMode
}

@AndroidEntryPoint
class ShareReceiverActivity : UdmActivity() {

    private val payloadState = mutableStateOf<ShareIntentParser.Payload?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableWindowTransitions()
        enableEdgeToEdge()

        val initialPayload = ShareIntentParser.parse(intent)
        if (initialPayload.urls.isEmpty() && initialPayload.torrentFileUris.isEmpty()) {
            Toast.makeText(applicationContext, R.string.error_no_valid_urls, Toast.LENGTH_SHORT).show()
            finishSilently()
            return
        }
        payloadState.value = initialPayload

        setContent {
            ShareReceiverHost(
                payload = payloadState.value,
                onShowToast = { msg ->
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                },
                onFinish = { finishSilently() }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val incoming = ShareIntentParser.parse(intent)
        if (incoming.urls.isNotEmpty() || incoming.torrentFileUris.isNotEmpty()) {
            payloadState.value = incoming
        }
    }

    private fun disableWindowTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun finishSilently() {
        if (!isFinishing && !isDestroyed) {
            finish()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareReceiverHost(
    payload: ShareIntentParser.Payload?,
    onShowToast: (String) -> Unit,
    onFinish: () -> Unit,
    viewModel: TylosViewModel = hiltViewModel(),
    torrentViewModel: TorrentViewModel = hiltViewModel()
) {
    val settings by viewModel.settings.collectAsState()
    val themeTokens by viewModel.activeThemeTokens.collectAsState()
    val torrentMode by torrentViewModel.sheetMode.collectAsState()
    val statusBanner by viewModel.statusBanner.collectAsState()

    val addedToastText = stringResource(R.string.share_in_added_toast)
    val torrentAddedMsg = stringResource(R.string.torrent_added_banner)
    val torrentUpdatedMsg = stringResource(R.string.torrent_updated_banner)

    var mode by remember { mutableStateOf<ShareSheetMode>(ShareSheetMode.Idle) }
    var torrentWasOpened by remember { mutableStateOf(false) }

    LaunchedEffect(payload) {
        val incoming = payload ?: return@LaunchedEffect
        torrentWasOpened = false
        when {
            incoming.torrentFileUris.isNotEmpty() -> {
                mode = ShareSheetMode.Torrent
                torrentViewModel.openFromTorrentUri(incoming.torrentFileUris.first())
            }
            incoming.urls.size == 1 && MagnetUriParser.isMagnetUri(incoming.urls.first()) -> {
                mode = ShareSheetMode.Torrent
                torrentViewModel.openFromMagnet(incoming.urls.first())
            }
            incoming.urls.size == 1 -> {
                mode = ShareSheetMode.Single(
                    url = incoming.urls.first(),
                    suggestedName = incoming.suggestedName.orEmpty()
                )
            }
            incoming.urls.size > 1 -> {
                val httpUrls = incoming.urls.filterNot { MagnetUriParser.isMagnetUri(it) }
                val firstMagnet = incoming.urls.firstOrNull { MagnetUriParser.isMagnetUri(it) }
                if (httpUrls.isNotEmpty()) {
                    mode = ShareSheetMode.Bulk(httpUrls.joinToString("\n"))
                } else if (firstMagnet != null) {
                    mode = ShareSheetMode.Torrent
                    torrentViewModel.openFromMagnet(firstMagnet)
                } else {
                    onFinish()
                }
            }
            else -> onFinish()
        }
    }

    LaunchedEffect(statusBanner) {
        val msg = statusBanner ?: return@LaunchedEffect
        onShowToast(msg)
        viewModel.clearBanner()
    }

    LaunchedEffect(torrentViewModel) {
        torrentViewModel.events.collect { event ->
            val msg = when (event) {
                is TorrentUiEvent.Added -> torrentAddedMsg
                is TorrentUiEvent.Updated -> torrentUpdatedMsg
            }
            onShowToast(msg)
            mode = ShareSheetMode.Finishing
            onFinish()
        }
    }

    LaunchedEffect(mode, torrentMode) {
        if (mode is ShareSheetMode.Torrent) {
            if (torrentMode !is TorrentSheetMode.Closed) {
                torrentWasOpened = true
            } else if (torrentWasOpened) {
                onFinish()
            }
        }
    }

    TylosTheme(
        tokens = themeTokens,
        themeMode = settings.themeMode
    ) {
        when (val active = mode) {
            is ShareSheetMode.Single -> {
                AddDownloadDialog(
                    initialUrl = active.url,
                    initialFileName = active.suggestedName,
                    viewModel = viewModel,
                    onOpenMagnet = { magnet ->
                        torrentWasOpened = false
                        mode = ShareSheetMode.Torrent
                        torrentViewModel.openFromMagnet(magnet)
                    },
                    onStartRequested = {
                        mode = ShareSheetMode.Finishing
                    },
                    onEnqueued = {
                        onShowToast(addedToastText)
                        onFinish()
                    },
                    onDismiss = {
                        if (mode is ShareSheetMode.Single) {
                            onFinish()
                        }
                    }
                )
            }

            is ShareSheetMode.Bulk -> {
                val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                ModalBottomSheet(
                    onDismissRequest = {
                        if (mode is ShareSheetMode.Bulk) {
                            onFinish()
                        }
                    },
                    sheetState = sheetState,
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .imePadding()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.action_bulk_add),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold
                            )
                            IconButton(
                                onClick = { onFinish() },
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.common_close),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        AddSheetBulkContent(
                            initialText = active.rawText,
                            viewModel = viewModel,
                            onStartRequested = {
                                mode = ShareSheetMode.Finishing
                            },
                            onCompleted = { summary ->
                                onShowToast(summary)
                                onFinish()
                            },
                            onDismiss = {
                                if (mode is ShareSheetMode.Bulk) {
                                    onFinish()
                                }
                            }
                        )
                    }
                }
            }

            ShareSheetMode.Torrent -> {
                TorrentPreviewSheet(viewModel = torrentViewModel)
            }

            ShareSheetMode.Idle,
            ShareSheetMode.Finishing -> Unit
        }
    }
}