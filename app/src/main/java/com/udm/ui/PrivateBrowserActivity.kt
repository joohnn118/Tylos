package com.udm.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.udm.R
import com.udm.browser.BrowserSearchEngine
import com.udm.browser.CompactSearchEngineChip
import com.udm.common.LatinText
import com.udm.download.DownloadHandoffClient
import com.udm.network.WebViewProxyBridge
import com.udm.storage.FileNameSanitizer
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject
import java.net.URLEncoder
import java.util.Locale

@AndroidEntryPoint
class PrivateBrowserActivity : UdmActivity() {
    @Inject lateinit var webViewProxyBridge: WebViewProxyBridge
    private var activeWebView: WebView? = null


    data class PendingPrivateDownload(
        val url: String,
        val suggestedName: String,
        val userAgent: String,
        val referer: String?,
        val cookie: String?
    )

    companion object {
        private const val EXTRA_INITIAL_URL = "extra_initial_url"
        private const val EXTRA_DEFAULT_TREE_URI = "extra_default_tree_uri"
        private const val PRIVATE_HOME_URL = "tylos://private"

        fun createIntent(
            context: Context,
            initialUrl: String? = null,
            defaultTreeUri: String? = null
        ): Intent = Intent(context, PrivateBrowserActivity::class.java).apply {
            putExtra(EXTRA_INITIAL_URL, initialUrl)
            putExtra(EXTRA_DEFAULT_TREE_URI, defaultTreeUri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Ensure a completely clean WebView storage state if Android cached the :private_browser process.
        if (savedInstanceState == null) {
            clearCookiesAndWebStorage()
        }

        val initialUrl = intent.getStringExtra(EXTRA_INITIAL_URL)
            ?.takeIf { it.isNotBlank() }
            ?: PRIVATE_HOME_URL
        val inheritedTreeUri = intent.getStringExtra(EXTRA_DEFAULT_TREE_URI)

        val privateScheme = darkColorScheme(
            primary = Color(0xFFA78BFA),
            onPrimary = Color(0xFF160E2E),
            secondary = Color(0xFFC4B5FD),
            background = Color(0xFF0E0B1A),
            surface = Color(0xFF171329),
            surfaceVariant = Color(0xFF231D3A),
            onBackground = Color(0xFFF3F0FF),
            onSurface = Color(0xFFF3F0FF),
            onSurfaceVariant = Color(0xFFB7AED6),
            outlineVariant = Color(0xFF393059)
        )

        setContent {
            MaterialTheme(colorScheme = privateScheme) {
                PrivateBrowserContent(
                    initialUrl = initialUrl,
                    inheritedTreeUri = inheritedTreeUri,
                    onBindWebView = { activeWebView = it },
                    onExitAndWipe = { wipeAndExit() }
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    private fun PrivateBrowserContent(
        initialUrl: String,
        inheritedTreeUri: String?,
        onBindWebView: (WebView) -> Unit,
        onExitAndWipe: () -> Unit
    ) {
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val scope = rememberCoroutineScope()
        val focusManager = LocalFocusManager.current
        val snackbarHostState = remember { SnackbarHostState() }
        val focusRequester = remember { FocusRequester() }
        var proxyReady by remember { mutableStateOf(false) }

        LaunchedEffect(Unit) {
            val snapshot = DownloadHandoffClient.fetchProxySnapshot(context)
            if (snapshot != null) {
                webViewProxyBridge.applySuspend(snapshot)
            }
            proxyReady = true
        }

        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && proxyReady) {
                    scope.launch {
                        val snapshot = DownloadHandoffClient.fetchProxySnapshot(context)
                        if (snapshot != null) {
                            webViewProxyBridge.apply(snapshot)
                        }
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        var currentUrl by rememberSaveable { mutableStateOf(initialUrl) }
        var addressText by rememberSaveable {
            mutableStateOf(if (initialUrl == PRIVATE_HOME_URL) "" else initialUrl)
        }
        var isEditingAddress by remember { mutableStateOf(false) }
        var isLoading by remember { mutableStateOf(false) }
        var progress by remember { mutableIntStateOf(0) }
        var canGoBack by rememberSaveable { mutableStateOf(false) }
        var canGoForward by rememberSaveable { mutableStateOf(false) }
        var privateSearchEngine by rememberSaveable { mutableStateOf(BrowserSearchEngine.DUCKDUCKGO) }
        var desktopMode by rememberSaveable { mutableStateOf(false) }
        var showMenu by remember { mutableStateOf(false) }
        var renderGeneration by rememberSaveable { mutableIntStateOf(0) }
        var sessionTreeUri by remember { mutableStateOf(inheritedTreeUri) }
        var pendingDownload by remember { mutableStateOf<PendingPrivateDownload?>(null) }

        val isStartPage = currentUrl.isBlank() || currentUrl == PRIVATE_HOME_URL
        val displayHost = remember(currentUrl) {
            if (isStartPage) ""
            else runCatching { Uri.parse(currentUrl).host.orEmpty() }
                .getOrDefault("")
                .removePrefix("www.")
                .lowercase(Locale.US)
        }
        val isHttps = !isStartPage && currentUrl.startsWith("https://", ignoreCase = true)

        val webViewRef = remember { mutableStateOf<WebView?>(null) }
        val invalidUrlMessage = stringResource(R.string.error_invalid_url)

        LaunchedEffect(isEditingAddress) {
            if (isEditingAddress) {
                runCatching { focusRequester.requestFocus() }
            }
        }

        BackHandler {
            when {
                isEditingAddress -> {
                    isEditingAddress = false
                    addressText = if (isStartPage) "" else currentUrl
                    focusManager.clearFocus()
                }
                !isStartPage && webViewRef.value?.canGoBack() == true -> {
                    webViewRef.value?.goBack()
                }
                !isStartPage -> {
                    webViewRef.value?.apply {
                        stopLoading()
                        removeAllViews()
                        destroy()
                    }
                    webViewRef.value = null
                    activeWebView = null
                    currentUrl = PRIVATE_HOME_URL
                    addressText = ""
                    canGoBack = false
                    canGoForward = false
                    isLoading = false
                    progress = 0
                }
                else -> onExitAndWipe()
            }
        }

        fun navigateTo(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            val target = when {
                trimmed.startsWith("http://", ignoreCase = true) ||
                        trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
                else -> "${privateSearchEngine.searchPrefix}${URLEncoder.encode(trimmed, "UTF-8")}"
            }
            addressText = target
            currentUrl = target
            isEditingAddress = false
            focusManager.clearFocus()
            webViewRef.value?.loadUrl(target)
        }

        val primaryColor = MaterialTheme.colorScheme.primary

        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(primaryColor.copy(alpha = 0.18f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = primaryColor,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            Text(
                                text = stringResource(R.string.private_browser_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Surface(
                            onClick = onExitAndWipe,
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = stringResource(R.string.browser_private_wipe_short),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isStartPage) {
                    PrivateStartPageContent(
                        selectedEngine = privateSearchEngine,
                        onSelectEngine = { privateSearchEngine = it },
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(bottom = 86.dp)
                    )
                } else if (!proxyReady) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else {
                    key(renderGeneration) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            onRelease = { wv ->
                                runCatching {
                                    wv.stopLoading()
                                    wv.removeAllViews()
                                    wv.destroy()
                                }
                                if (webViewRef.value === wv) webViewRef.value = null
                                if (activeWebView === wv) activeWebView = null
                            },
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    val cm = CookieManager.getInstance()
                                    cm.setAcceptCookie(true)
                                    cm.setAcceptThirdPartyCookies(this, false)

                                    settings.apply {
                                        javaScriptEnabled = true
                                        domStorageEnabled = true
                                        @Suppress("DEPRECATION")
                                        databaseEnabled = false
                                        cacheMode = WebSettings.LOAD_NO_CACHE
                                        @Suppress("DEPRECATION")
                                        saveFormData = false
                                        useWideViewPort = true
                                        loadWithOverviewMode = true
                                        builtInZoomControls = true
                                        displayZoomControls = false
                                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                        if (desktopMode) {
                                            userAgentString = DESKTOP_UA
                                        }
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                            safeBrowsingEnabled = true
                                        }
                                    }

                                    webViewClient = object : WebViewClient() {
                                        override fun onReceivedHttpAuthRequest(
                                            view: WebView?,
                                            handler: HttpAuthHandler?,
                                            host: String?,
                                            realm: String?
                                        ) {
                                            if (!webViewProxyBridge.handleHttpAuthRequest(host, realm, handler)) {
                                                super.onReceivedHttpAuthRequest(view, handler, host, realm)
                                            }
                                        }

                                        override fun shouldOverrideUrlLoading(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): Boolean {
                                            val targetUri = request?.url ?: return false
                                            val scheme = targetUri.scheme?.lowercase().orEmpty()
                                            return !(scheme == "http" || scheme == "https")
                                        }


                                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                            isLoading = true
                                            if (!url.isNullOrBlank()) {
                                                currentUrl = url
                                                if (!isEditingAddress) addressText = url
                                            }
                                            canGoBack = view?.canGoBack() == true
                                            canGoForward = view?.canGoForward() == true
                                        }

                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            isLoading = false
                                            if (!url.isNullOrBlank()) {
                                                currentUrl = url
                                                if (!isEditingAddress) addressText = url
                                            }
                                            canGoBack = view?.canGoBack() == true
                                            canGoForward = view?.canGoForward() == true
                                        }

                                        override fun onRenderProcessGone(
                                            view: WebView?,
                                            detail: RenderProcessGoneDetail?
                                        ): Boolean {
                                            webViewRef.value = null
                                            activeWebView = null
                                            view?.apply {
                                                stopLoading()
                                                removeAllViews()
                                                destroy()
                                            }
                                            isLoading = false
                                            progress = 0
                                            renderGeneration++
                                            return true
                                        }
                                    }

                                    webChromeClient = object : WebChromeClient() {
                                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                            progress = newProgress
                                            isLoading = newProgress in 1..99
                                        }
                                    }

                                    setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                                        val isHttpOrHttps = url.startsWith("http://", ignoreCase = true) ||
                                                url.startsWith("https://", ignoreCase = true)
                                        if (!isHttpOrHttps) {
                                            scope.launch {
                                                snackbarHostState.showSnackbar(invalidUrlMessage)
                                            }
                                            return@setDownloadListener
                                        }
                                        val guessedName = FileNameSanitizer.sanitize(
                                            URLUtil.guessFileName(url, contentDisposition, mimetype)
                                        )
                                        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                                        pendingDownload = PendingPrivateDownload(
                                            url = url,
                                            suggestedName = guessedName,
                                            userAgent = userAgent,
                                            referer = currentUrl,
                                            cookie = cookie
                                        )
                                    }

                                    webViewRef.value = this
                                    onBindWebView(this)
                                    loadUrl(currentUrl)
                                }
                            }
                        )
                    }
                }

                // Bottom Floating Capsule Omnibox (Tylos 3.0 Private Style)
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    tonalElevation = 8.dp,
                    shadowElevation = 10.dp,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isEditingAddress) primaryColor.copy(alpha = 0.75f)
                        else primaryColor.copy(alpha = 0.32f)
                    ),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(28.dp))
                    ) {
                        if (isEditingAddress) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                IconButton(
                                    onClick = {
                                        isEditingAddress = false
                                        addressText = if (isStartPage) "" else currentUrl
                                        focusManager.clearFocus()
                                    },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = stringResource(R.string.common_cancel),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }

                                CompactSearchEngineChip(
                                    selectedEngine = privateSearchEngine,
                                    onSelectEngine = { privateSearchEngine = it },
                                    compact = true
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 38.dp),
                                        contentAlignment = Alignment.CenterStart
                                    ) {
                                        if (addressText.isEmpty()) {
                                            Text(
                                                text = stringResource(R.string.hint_search_or_url),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        BasicTextField(
                                            value = addressText,
                                            onValueChange = { addressText = it },
                                            singleLine = true,
                                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                                color = MaterialTheme.colorScheme.onSurface
                                            ),
                                            cursorBrush = SolidColor(primaryColor),
                                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                            keyboardActions = KeyboardActions(onGo = { navigateTo(addressText) }),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .focusRequester(focusRequester)
                                        )
                                    }
                                }

                                if (addressText.isNotEmpty()) {
                                    IconButton(
                                        onClick = { addressText = "" },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = stringResource(R.string.action_clear),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }

                                FilledTonalIconButton(
                                    onClick = { navigateTo(addressText) },
                                    enabled = addressText.isNotBlank(),
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                        contentDescription = stringResource(R.string.action_start),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (!isStartPage) {
                                    IconButton(
                                        onClick = { webViewRef.value?.goBack() },
                                        enabled = canGoBack,
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = stringResource(R.string.browser_back),
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
                                        .clickable {
                                            addressText = if (isStartPage) "" else currentUrl
                                            isEditingAddress = true
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (isStartPage) {
                                        CompactSearchEngineChip(
                                            selectedEngine = privateSearchEngine,
                                            onSelectEngine = { privateSearchEngine = it },
                                            compact = true
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (isHttps) Icons.Default.Lock else Icons.Default.Warning,
                                            contentDescription = null,
                                            tint = if (isHttps) primaryColor else MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                    Text(
                                        text = when {
                                            isStartPage -> stringResource(R.string.hint_search_or_url)
                                            displayHost.isNotBlank() -> LatinText.host(displayHost)
                                            else -> LatinText.url(currentUrl)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isStartPage) FontWeight.Normal else FontWeight.SemiBold,
                                        color = if (isStartPage) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (!isStartPage) {
                                        Icon(
                                            imageVector = if (isLoading) Icons.Default.Close else Icons.Default.Refresh,
                                            contentDescription = stringResource(
                                                if (isLoading) R.string.browser_stop else R.string.browser_reload
                                            ),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .size(18.dp)
                                                .clickable {
                                                    if (isLoading) webViewRef.value?.stopLoading()
                                                    else webViewRef.value?.reload()
                                                }
                                        )
                                    }
                                }

                                Box {
                                    IconButton(
                                        onClick = { showMenu = true },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.MoreVert,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showMenu,
                                        onDismissRequest = { showMenu = false }
                                    ) {
                                        if (!isStartPage) {
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        stringResource(
                                                            if (isLoading) R.string.browser_stop
                                                            else R.string.browser_reload
                                                        )
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = if (isLoading) Icons.Default.Close else Icons.Default.Refresh,
                                                        contentDescription = null
                                                    )
                                                },
                                                onClick = {
                                                    showMenu = false
                                                    if (isLoading) webViewRef.value?.stopLoading()
                                                    else webViewRef.value?.reload()
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.browser_forward)) },
                                                leadingIcon = {
                                                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
                                                },
                                                enabled = canGoForward,
                                                onClick = {
                                                    showMenu = false
                                                    webViewRef.value?.goForward()
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.browser_home)) },
                                                leadingIcon = { Icon(Icons.Default.Home, contentDescription = null) },
                                                onClick = {
                                                    showMenu = false
                                                    webViewRef.value?.apply {
                                                        stopLoading()
                                                        removeAllViews()
                                                        destroy()
                                                    }
                                                    webViewRef.value = null
                                                    activeWebView = null
                                                    currentUrl = PRIVATE_HOME_URL
                                                    addressText = ""
                                                    canGoBack = false
                                                    canGoForward = false
                                                    isLoading = false
                                                }
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.browser_desktop_site)) },
                                            leadingIcon = { Icon(Icons.Default.AccountBox, contentDescription = null) },
                                            trailingIcon = {
                                                if (desktopMode) {
                                                    Icon(Icons.Default.Check, contentDescription = null, tint = primaryColor)
                                                }
                                            },
                                            onClick = {
                                                showMenu = false
                                                desktopMode = !desktopMode
                                                webViewRef.value?.let { wv ->
                                                    wv.settings.userAgentString = if (desktopMode) {
                                                        DESKTOP_UA
                                                    } else {
                                                        WebSettings.getDefaultUserAgent(context)
                                                    }
                                                    wv.reload()
                                                }
                                            }
                                        )
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.private_browser_exit)) },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.Delete,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.error
                                                )
                                            },
                                            onClick = {
                                                showMenu = false
                                                onExitAndWipe()
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        if (!isStartPage && progress in 1..99) {
                            LinearProgressIndicator(
                                progress = { (progress / 100f).coerceIn(0f, 1f) },
                                color = primaryColor,
                                trackColor = Color.Transparent,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(2.5.dp)
                            )
                        }
                    }
                }
            }
        }

        pendingDownload?.let { req ->
            PrivateDownloadHandoffDialog(
                request = req,
                initialTreeUri = sessionTreeUri,
                onDismiss = { pendingDownload = null },
                onConfirm = { finalName, treeUri, allowHttp, attachCookies ->
                    pendingDownload = null
                    sessionTreeUri = treeUri
                    scope.launch {
                        val result = DownloadHandoffClient.sendDownload(
                            context = this@PrivateBrowserActivity,
                            url = req.url,
                            fileName = FileNameSanitizer.sanitize(finalName),
                            userAgent = req.userAgent,
                            referer = req.referer,
                            cookie = if (attachCookies) req.cookie else null,
                            destinationTreeUri = treeUri,
                            allowInsecureHttp = allowHttp,
                            isPrivate = true
                        )
                        val bannerMsg = when {
                            result.success && result.isDuplicate ->
                                getString(R.string.private_handoff_duplicate)
                            result.success ->
                                getString(R.string.private_handoff_success)
                            else ->
                                getString(R.string.private_handoff_failed, result.errorCode ?: "error")
                        }
                        snackbarHostState.showSnackbar(bannerMsg)
                    }
                }
            )
        }
    }
    @Composable
    private fun PrivateStartPageContent(
        selectedEngine: BrowserSearchEngine,
        onSelectEngine: (BrowserSearchEngine) -> Unit,
        modifier: Modifier = Modifier
    ) {
        val primaryColor = MaterialTheme.colorScheme.primary
        Box(
            modifier = modifier
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.5.dp, primaryColor.copy(alpha = 0.55f), RoundedCornerShape(22.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = primaryColor,
                        modifier = Modifier.size(34.dp)
                    )
                }

                Text(
                    text = stringResource(R.string.browser_private_start_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold
                )

                Text(
                    text = stringResource(R.string.browser_private_start_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.25f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = primaryColor,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.browser_private_mode_banner),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                CompactSearchEngineChip(
                    selectedEngine = selectedEngine,
                    onSelectEngine = onSelectEngine,
                    compact = false
                )
            }
        }
    }
    @Composable
    private fun PrivateDownloadHandoffDialog(
        request: PendingPrivateDownload,
        initialTreeUri: String?,
        onDismiss: () -> Unit,
        onConfirm: (fileName: String, treeUri: String, allowHttp: Boolean, attachCookies: Boolean) -> Unit
    ) {
        var fileName by remember { mutableStateOf(request.suggestedName) }
        var selectedTreeUri by remember { mutableStateOf(initialTreeUri) }
        var folderError by remember { mutableStateOf<String?>(null) }
        var allowHttp by remember { mutableStateOf(false) }
        var attachCookies by remember { mutableStateOf(!request.cookie.isNullOrBlank()) }

        val isHttp = request.url.startsWith("http://", ignoreCase = true)

        val folderPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocumentTree()
        ) { uri: Uri? ->
            if (uri != null) {
                val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                    ?: uri.lastPathSegment
                    ?: ""
                val normalized = docId.lowercase(Locale.US)
                if (normalized == "primary:" ||
                    normalized == "primary:download" ||
                    normalized == "primary:downloads"
                ) {
                    folderError = "Please select a subfolder rather than root storage or Downloads."
                    return@rememberLauncherForActivityResult
                }

                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
                folderError = null
                selectedTreeUri = uri.toString()
            }
        }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.add_download_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = request.url,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    OutlinedTextField(
                        value = fileName,
                        onValueChange = { fileName = it },
                        label = { Text(stringResource(R.string.label_file_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = stringResource(R.string.warning_private_download_disk),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )

                    OutlinedButton(
                        onClick = { folderPicker.launch(null) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.AddCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (selectedTreeUri != null) {
                                stringResource(R.string.private_download_folder_selected)
                            } else {
                                stringResource(R.string.private_download_choose_folder)
                            }
                        )
                    }

                    if (folderError != null) {
                        Text(
                            text = folderError!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else if (selectedTreeUri == null) {
                        Text(
                            text = stringResource(R.string.private_download_folder_required),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    if (isHttp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.warning_insecure_http),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(checked = allowHttp, onCheckedChange = { allowHttp = it })
                        }
                    }

                    if (!request.cookie.isNullOrBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.label_attach_session_cookies),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(checked = attachCookies, onCheckedChange = { attachCookies = it })
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = selectedTreeUri != null && (!isHttp || allowHttp),
                    onClick = {
                        onConfirm(
                            fileName.ifBlank { request.suggestedName },
                            selectedTreeUri!!,
                            allowHttp,
                            attachCookies
                        )
                    }
                ) {
                    Text(stringResource(R.string.action_start))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    private fun wipeAndExit() {
        purgeEphemeralWebStorage()
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        if (isFinishing) {
            purgeEphemeralWebStorage()
        } else {
            detachWebViewForRecreation()
        }
        super.onDestroy()
    }

    private fun detachWebViewForRecreation() {
        runCatching {
            activeWebView?.apply {
                stopLoading()
                removeAllViews()
                destroy()
            }
            activeWebView = null
        }
    }

    private fun clearCookiesAndWebStorage() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }
    }

    private fun purgeEphemeralWebStorage() {
        runCatching {
            activeWebView?.apply {
                stopLoading()
                loadUrl("about:blank")
                clearHistory()
                clearCache(true)
                clearFormData()
                removeAllViews()
                destroy()
            }
            activeWebView = null
        }
        clearCookiesAndWebStorage()
    }
}
private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
