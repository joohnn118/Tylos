package com.udm.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.LatinText
import com.udm.data.BookmarkEntity
import com.udm.data.BrowserHistoryEntity
import com.udm.torrent.MagnetUriParser

private data class LocalSuggestionItem(
    val title: String,
    val url: String,
    val isBookmark: Boolean
)

@Composable
fun BrowserSearchOverlay(
    initialQuery: String,
    searchEngine: BrowserSearchEngine,
    clipboardUrl: String?,
    bookmarks: List<BookmarkEntity>,
    history: List<BrowserHistoryEntity>,
    onSelectEngine: (BrowserSearchEngine) -> Unit,
    onSubmit: (String) -> Unit,
    onDownloadUrl: (String) -> Unit,
    onPasteRequest: () -> String?,
    onEmptyClipboard: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusRequester = remember { FocusRequester() }
    val primaryColor = MaterialTheme.colorScheme.primary

    var fieldValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = initialQuery,
                selection = TextRange(0, initialQuery.length)
            )
        )
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    val trimmedQuery = fieldValue.text.trim()
    val looksLikeDirectUrl = remember(trimmedQuery) {
        trimmedQuery.isNotBlank() && (
                trimmedQuery.startsWith("http://", true) ||
                        trimmedQuery.startsWith("https://", true) ||
                        MagnetUriParser.isMagnetUri(trimmedQuery) ||
                        (trimmedQuery.contains('.') && !trimmedQuery.contains(' '))
                )
    }

    val suggestions = remember(trimmedQuery, bookmarks, history) {
        val seen = LinkedHashSet<String>()
        val results = mutableListOf<LocalSuggestionItem>()

        fun matches(title: String, url: String): Boolean {
            if (trimmedQuery.isBlank()) return true
            return title.contains(trimmedQuery, ignoreCase = true) ||
                    url.contains(trimmedQuery, ignoreCase = true)
        }

        for (bm in bookmarks) {
            if (bm.url.isBlank() || bm.url == TYLOS_HOME_URL) continue
            if (!matches(bm.title, bm.url)) continue
            val key = bm.url.trimEnd('/').lowercase()
            if (seen.add(key)) {
                results.add(
                    LocalSuggestionItem(
                        title = bm.title.ifBlank { normalizeHost(bm.url).ifBlank { bm.url } },
                        url = bm.url,
                        isBookmark = true
                    )
                )
            }
            if (results.size >= 8) break
        }

        if (results.size < 8) {
            for (h in history) {
                if (h.url.isBlank() || h.url == TYLOS_HOME_URL) continue
                if (!matches(h.title, h.url)) continue
                val key = h.url.trimEnd('/').lowercase()
                if (seen.add(key)) {
                    results.add(
                        LocalSuggestionItem(
                            title = h.title.ifBlank { normalizeHost(h.url).ifBlank { h.url } },
                            url = h.url,
                            isBookmark = false
                        )
                    )
                }
                if (results.size >= 8) break
            }
        }
        results
    }

    fun insertHelperToken(token: String) {
        val currentText = fieldValue.text
        val start = fieldValue.selection.min.coerceIn(0, currentText.length)
        val end = fieldValue.selection.max.coerceIn(start, currentText.length)
        val updated = buildString {
            append(currentText, 0, start)
            append(token)
            append(currentText, end, currentText.length)
        }
        val nextCursor = start + token.length
        fieldValue = TextFieldValue(
            text = updated,
            selection = TextRange(nextCursor)
        )
    }

    Surface(
        color = MaterialTheme.colorScheme.background.copy(alpha = 0.98f),
        modifier = modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .imePadding()
        ) {
            // 1. Focused Omnibox Capsule
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
                shadowElevation = 4.dp,
                border = BorderStroke(1.2.dp, primaryColor.copy(alpha = 0.65f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_cancel),
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    CompactSearchEngineChip(
                        selectedEngine = searchEngine,
                        onSelectEngine = onSelectEngine,
                        compact = true
                    )

                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 38.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (fieldValue.text.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.hint_search_or_url),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = fieldValue,
                                onValueChange = { fieldValue = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                cursorBrush = SolidColor(primaryColor),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = {
                                        if (trimmedQuery.isNotBlank()) onSubmit(trimmedQuery)
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                            )
                        }
                    }

                    if (fieldValue.text.isNotEmpty()) {
                        IconButton(
                            onClick = { fieldValue = TextFieldValue("") },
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
                        onClick = {
                            if (trimmedQuery.isNotBlank()) onSubmit(trimmedQuery)
                        },
                        enabled = trimmedQuery.isNotBlank(),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = stringResource(R.string.action_start),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // 2. Smart Clipboard Card + Instant Bookmarks/History Suggestions
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!clipboardUrl.isNullOrBlank()) {
                    item(key = "smart_clipboard_card") {
                        SmartClipboardLinkCard(
                            url = clipboardUrl,
                            onOpen = { onSubmit(clipboardUrl) },
                            onDownload = { onDownloadUrl(clipboardUrl) }
                        )
                    }
                }

                if (trimmedQuery.isNotBlank()) {
                    item(key = "primary_query_action") {
                        Surface(
                            onClick = { onSubmit(trimmedQuery) },
                            shape = RoundedCornerShape(16.dp),
                            color = primaryColor.copy(alpha = 0.10f),
                            border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.28f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = if (looksLikeDirectUrl) Icons.AutoMirrored.Filled.ArrowForward else Icons.Default.Search,
                                    contentDescription = null,
                                    tint = primaryColor,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (looksLikeDirectUrl) {
                                        stringResource(R.string.browser_go_to_address, LatinText.url(trimmedQuery))
                                    } else {
                                        stringResource(R.string.browser_search_with_engine, searchEngine.label, trimmedQuery)
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                if (suggestions.isNotEmpty()) {
                    item(key = "suggestions_header") {
                        Text(
                            text = stringResource(R.string.browser_suggestions_recent),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp)
                        )
                    }

                    items(suggestions, key = { "sug_${it.isBookmark}_${it.url}" }) { item ->
                        SuggestionRow(
                            item = item,
                            onOpen = { onSubmit(item.url) },
                            onFillInput = {
                                fieldValue = TextFieldValue(
                                    text = item.url,
                                    selection = TextRange(item.url.length)
                                )
                            }
                        )
                    }
                }
            }
            // 3. Slim, Context-Aware Keyboard Accessory Bar
            val showDomainTokens = trimmedQuery.isNotBlank() && !trimmedQuery.contains(' ')
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        onClick = {
                            val pasted = onPasteRequest()
                            if (!pasted.isNullOrBlank()) {
                                insertHelperToken(pasted)
                            } else {
                                onEmptyClipboard()
                            }
                        },
                        shape = CircleShape,
                        color = primaryColor.copy(alpha = 0.14f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            ClipboardVectorIcon(
                                tint = primaryColor,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.action_paste),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = primaryColor
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = showDomainTokens,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(".com", ".ir", "/").forEach { token ->
                                TypingHelperChip(
                                    label = BidiText.ltr(token),
                                    highlighted = false,
                                    onClick = { insertHelperToken(token) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartClipboardLinkCard(
    url: String,
    onOpen: () -> Unit,
    onDownload: () -> Unit
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f),
        border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.38f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.clipboard_detected_title),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = primaryColor
                )
                Text(
                    text = LatinText.url(url),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onOpen,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 38.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_open))
                }

                Button(
                    onClick = onDownload,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 38.dp)
                ) {
                    DownloadArrowVectorIcon(
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_download))
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(
    item: LocalSuggestionItem,
    onOpen: () -> Unit,
    onFillInput: () -> Unit
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onOpen)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(
                    if (item.isBookmark) primaryColor.copy(alpha = 0.14f)
                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (item.isBookmark) Icons.Default.Star else Icons.Default.Refresh,
                contentDescription = null,
                tint = if (item.isBookmark) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(17.dp)
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = BidiText.auto(item.title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = LatinText.url(item.url),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        IconButton(
            onClick = onFillInput,
            modifier = Modifier.size(34.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Edit,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun TypingHelperChip(
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (highlighted) {
            primaryColor.copy(alpha = 0.16f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        }
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (highlighted) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
        )
    }
}
