package com.udm.browser

import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.udm.R
import com.udm.common.BidiText
import com.udm.common.ByteFormat
import com.udm.common.ContextLocale
import com.udm.common.LatinText
import com.udm.common.LocaleNumbers
import com.udm.common.NaturalSort
import com.udm.torrent.MagnetUriParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

object BrowserUrlCleaner {
    private val exactTrackingParams = setOf(
        "fbclid", "gclid", "dclid", "gbraid", "wbraid", "msclkid",
        "yclid", "igshid", "si", "mc_cid", "mc_eid", "_hsenc", "_hsmi",
        "hsctatracking", "vero_id", "mkt_tok", "spm", "scm", "ref_src",
        "ref_url", "feature", "src_cmp", "oly_anon_id", "oly_enc_id"
    )

    fun clean(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (!(trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true))) {
            return trimmed
        }
        return runCatching {
            val uri = Uri.parse(trimmed)
            val paramNames = uri.queryParameterNames
            if (paramNames.isEmpty()) return trimmed

            val kept = mutableListOf<Pair<String, String>>()
            var strippedAny = false
            for (name in paramNames) {
                val lower = name.lowercase(Locale.US)
                val isTracker = lower.startsWith("utm_") ||
                        lower.startsWith("hsa_") ||
                        lower.startsWith("pk_") ||
                        lower in exactTrackingParams
                if (isTracker) {
                    strippedAny = true
                } else {
                    uri.getQueryParameters(name).forEach { value ->
                        kept.add(name to value)
                    }
                }
            }
            if (!strippedAny) return trimmed

            val builder = uri.buildUpon().clearQuery()
            kept.forEach { (k, v) -> builder.appendQueryParameter(k, v) }
            builder.build().toString()
        }.getOrDefault(trimmed)
    }
}

object BrowserPowerTools {
    private val json = Json { ignoreUnknownKeys = true }

    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "flv", "3gp", "ts", "m3u8")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "flac", "ogg", "opus", "wav", "aac", "wma")
    private val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "xz", "bz2", "iso", "dmg")
    private val APK_EXTS = setOf("apk", "apks", "xapk", "obb", "exe", "msi", "deb", "rpm", "torrent")
    private val DOC_EXTS = setOf("pdf", "epub", "mobi", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "srt", "ass")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "avif", "bmp")
    private val ALL_KNOWN_FILE_EXTS = VIDEO_EXTS + AUDIO_EXTS + ARCHIVE_EXTS + APK_EXTS + DOC_EXTS + IMAGE_EXTS

    const val HARVEST_LINKS_JS = """
        (function() {
            var seen = {};
            var items = [];
            function pushLink(u, text, forceFile) {
                if (!u || typeof u !== 'string') return;
                u = u.trim();
                if (!(u.indexOf('http://') === 0 || u.indexOf('https://') === 0 || u.indexOf('magnet:?') === 0)) return;
                var key = u.split('#')[0];
                if (seen[key]) return;
                seen[key] = true;
                var cleanText = (text || '').replace(/\s+/g, ' ').trim().slice(0, 90);
                items.push({ u: key, t: cleanText, f: !!forceFile });
            }
            Array.prototype.forEach.call(document.querySelectorAll('a[href]'), function(a) {
                var href = a.href || a.getAttribute('href') || '';
                var label = a.getAttribute('download') || a.innerText || a.textContent || a.title || '';
                pushLink(href, label, a.hasAttribute('download'));
            });
            Array.prototype.forEach.call(document.querySelectorAll('video, audio, source'), function(el) {
                pushLink(el.currentSrc || el.src || el.getAttribute('src'), el.title || '', true);
            });
            return JSON.stringify(items.slice(0, 300));
        })();
    """

    fun parseHarvestedLinks(rawEvalResult: String?): List<HarvestedPageLink> {
        if (rawEvalResult.isNullOrBlank() || rawEvalResult == "null") return emptyList()
        val unquoted = runCatching { json.decodeFromString<String>(rawEvalResult) }
            .getOrElse { rawEvalResult.trim().removeSurrounding("\"") }
        val array = runCatching { json.parseToJsonElement(unquoted).jsonArray }.getOrNull()
            ?: return emptyList()

        val seen = LinkedHashSet<String>()
        val results = mutableListOf<HarvestedPageLink>()

        for (el in array) {
            val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
            val rawUrl = obj["u"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (rawUrl.isBlank() || !seen.add(rawUrl)) continue
            val rawText = obj["t"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val forcedDownload = obj["f"]?.jsonPrimitive?.contentOrNull == "true"

            val ext = extractExtension(rawUrl)
            val kind = classifyKind(rawUrl, ext)
            val isDirect = forcedDownload ||
                    kind != HarvestLinkKind.OTHER ||
                    MagnetUriParser.isMagnetUri(rawUrl) ||
                    hasExplicitDownloadParam(rawUrl)

            val fallbackName = runCatching {
                Uri.parse(rawUrl).lastPathSegment?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: normalizeHost(rawUrl).ifBlank { rawUrl }
            results.add(
                HarvestedPageLink(
                    url = rawUrl,
                    label = rawText.ifBlank { fallbackName },
                    extension = ext,
                    kind = kind,
                    isDirectFile = isDirect
                )
            )
        }
        val m3u8Hosts = results
            .filter { it.extension.equals("m3u8", ignoreCase = true) }
            .mapTo(HashSet()) { normalizeHost(it.url) }
        val consolidated = if (m3u8Hosts.isNotEmpty()) {
            results.filterNot { item ->
                item.extension.equals("ts", ignoreCase = true) && normalizeHost(item.url) in m3u8Hosts
            }
        } else {
            results
        }
        return NaturalSort.sorted(consolidated) { harvestedNaturalSortKey(it) }
    }

    private fun harvestedNaturalSortKey(item: HarvestedPageLink): String {
        val lastSeg = runCatching {
            Uri.decode(Uri.parse(item.url).lastPathSegment.orEmpty())
        }.getOrDefault("")
        val primary = if (lastSeg.contains('.') && lastSeg.length >= 3) {
            LatinText.toAsciiDigits(lastSeg)
        } else {
            LatinText.toAsciiDigits(item.label)
        }
        val secondary = LatinText.toAsciiDigits(item.label)
        return "$primary\u0000$secondary\u0000${LatinText.toAsciiDigits(item.url)}"
    }
    private fun extractExtension(url: String): String {
        if (MagnetUriParser.isMagnetUri(url)) return "magnet"
        val parsed = runCatching { Uri.parse(url) }.getOrNull()
        val path = parsed?.path.orEmpty().ifBlank { url.substringBefore('?').substringBefore('#') }
        val lastSeg = path.substringAfterLast('/', "")
        val pathExt = lastSeg.substringAfterLast('.', "").lowercase(Locale.US)
        if (pathExt in ALL_KNOWN_FILE_EXTS && pathExt != lastSeg.lowercase(Locale.US)) {
            return pathExt
        }
        // Also inspect URL query params for hidden direct files (e.g. ?file=part1.rar or ?filename=ep01.mp4)
        if (parsed != null) {
            for (name in parsed.queryParameterNames) {
                val value = parsed.getQueryParameter(name).orEmpty()
                val seg = value.substringAfterLast('/').substringAfterLast('\\')
                val qExt = seg.substringAfterLast('.', "").lowercase(Locale.US)
                if (qExt in ALL_KNOWN_FILE_EXTS && qExt != seg.lowercase(Locale.US)) {
                    return qExt
                }
            }
        }
        return ""
    }

    private fun classifyKind(url: String, ext: String): HarvestLinkKind = when {
        MagnetUriParser.isMagnetUri(url) -> HarvestLinkKind.ARCHIVE
        ext in VIDEO_EXTS -> HarvestLinkKind.VIDEO
        ext in AUDIO_EXTS -> HarvestLinkKind.AUDIO
        ext in ARCHIVE_EXTS -> HarvestLinkKind.ARCHIVE
        ext in APK_EXTS -> HarvestLinkKind.APK
        ext in DOC_EXTS -> HarvestLinkKind.DOCUMENT
        ext in IMAGE_EXTS -> HarvestLinkKind.IMAGE
        else -> HarvestLinkKind.OTHER
    }

    private fun hasExplicitDownloadParam(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains("download=1") ||
                lower.contains("download=true") ||
                lower.contains("attachment=1") ||
                lower.contains("response-content-disposition=attachment")
    }
    fun buildReaderModeJs(isDark: Boolean): String {
        val bg = if (isDark) "#0F1117" else "#FAF9F6"
        val fg = if (isDark) "#E5E7EB" else "#1F2937"
        val muted = if (isDark) "#9CA3AF" else "#6B7280"
        val link = if (isDark) "#60A5FA" else "#2563EB"
        return """
            (function() {
                try {
                    var existing = document.getElementById('__tylos_reader_overlay');
                    if (existing) {
                        existing.remove();
                        document.documentElement.style.overflow = '';
                        return 'OFF';
                    }
                    if (!document.body) return 'EMPTY';

                    var NOISE_SEL = 'nav, footer, aside, script, style, noscript, template, svg, iframe, form, button, [role="navigation"], [role="banner"], [role="contentinfo"], [aria-hidden="true"], .sidebar, .widget, .comments, #comments, .comment-list, .related-posts, .share-buttons, .breadcrumb, .breadcrumbs, .pagination, .menu, .navbar';

                    function isVisible(el) {
                        if (!el || el.nodeType !== 1 || el.hidden) return false;
                        var st = window.getComputedStyle ? window.getComputedStyle(el) : null;
                        if (st && (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0')) return false;
                        return true;
                    }

                    function isNoise(el, stopAt) {
                        var cur = el;
                        while (cur && cur !== stopAt && cur !== document.body && cur.nodeType === 1) {
                            if (cur.matches && cur.matches(NOISE_SEL)) return true;
                            cur = cur.parentElement;
                        }
                        return false;
                    }

                    function escapeHtml(s) {
                        return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
                    }

                    function linkTextRatio(el, totalLen) {
                        if (totalLen <= 0 || !el.querySelectorAll) return 0;
                        var links = el.querySelectorAll('a');
                        var linkLen = 0;
                        for (var i = 0; i < links.length; i++) {
                            linkLen += ((links[i].innerText || links[i].textContent || '').trim()).length;
                        }
                        return linkLen / totalLen;
                    }

                    function scoreContainer(el) {
                        if (!isVisible(el) || isNoise(el, document.body)) return 0;
                        var raw = (el.innerText || '').trim();
                        if (raw.length < 100) return 0;
                        var ratio = linkTextRatio(el, raw.length);
                        if (ratio > 0.65 && raw.length < 1500) return raw.length * 0.15;
                        var pCount = el.querySelectorAll('p').length;
                        return raw.length * (1 - Math.min(0.6, ratio * 0.7)) + Math.min(pCount, 40) * 35;
                    }

                    var candidateSel = 'article, main, [role="main"], .post-content, .article-body, .entry-content, .post-body, .content-body, .story-body, .single-content, .post_content, .article-content, .entry, #article, #content, #main, .content';
                    var candidates = document.querySelectorAll(candidateSel);
                    var root = document.body;
                    var bestScore = 0;
                    for (var c = 0; c < candidates.length; c++) {
                        var sc = scoreContainer(candidates[c]);
                        if (sc > bestScore) {
                            bestScore = sc;
                            root = candidates[c];
                        }
                    }
                    if (bestScore < 140) {
                        root = document.body;
                    }

                    var collected = [];
                    var seenText = {};
                    var totalChars = 0;
                    var collectedEls = [];

                    function pushBlock(tag, txt) {
                        if (collected.length >= 250) return;
                        var clean = txt.replace(/\s+/g, ' ').trim();
                        if (!clean) return;
                        var key = clean.slice(0, 120);
                        if (seenText[key]) return;
                        seenText[key] = true;
                        totalChars += clean.length;
                        var safe = escapeHtml(clean);
                        if (tag === 'h1' || tag === 'h2' || tag === 'h3' || tag === 'h4') {
                            collected.push('<' + tag + ' dir="auto" style="margin:20px 0 10px;line-height:1.4;">' + safe + '</' + tag + '>');
                        } else if (tag === 'blockquote') {
                            collected.push('<blockquote dir="auto" style="border-inline-start:3px solid $link;padding-inline-start:12px;color:$muted;margin:14px 0;line-height:1.75;">' + safe + '</blockquote>');
                        } else if (tag === 'pre') {
                            collected.push('<pre dir="ltr" style="overflow-x:auto;padding:12px;border-radius:10px;background:rgba(128,128,128,0.14);font-size:0.88em;line-height:1.55;margin:14px 0;">' + escapeHtml(txt.trim()) + '</pre>');
                        } else if (tag === 'li') {
                            collected.push('<p dir="auto" style="margin:0 0 10px;padding-inline-start:12px;line-height:1.75;font-size:1.0em;">• ' + safe + '</p>');
                        } else {
                            collected.push('<p dir="auto" style="margin:0 0 15px;line-height:1.85;font-size:1.05em;">' + safe + '</p>');
                        }
                    }

                    function hasCollectedAncestor(el) {
                        var p = el.parentElement;
                        while (p && p !== root) {
                            if (collectedEls.indexOf(p) !== -1) return true;
                            p = p.parentElement;
                        }
                        return false;
                    }

                    function extractSemantic(container) {
                        var nodes = container.querySelectorAll('h1, h2, h3, h4, p, li, blockquote, pre');
                        for (var i = 0; i < nodes.length; i++) {
                            var el = nodes[i];
                            if (!isVisible(el) || isNoise(el, container) || hasCollectedAncestor(el)) continue;
                            var tag = el.tagName.toLowerCase();
                            if (tag === 'li' && el.querySelector('h1, h2, h3, h4, p, blockquote, pre')) continue;
                            var txt = (el.innerText || '').trim();
                            if (!txt) continue;
                            var isHeading = /^h[1-4]$/.test(tag);
                            if (isHeading && txt.length < 3) continue;
                            if (!isHeading && tag !== 'pre') {
                                if (txt.length < 12) continue;
                                if (tag === 'li' && txt.length < 35 && linkTextRatio(el, txt.length) > 0.75) continue;
                                if (txt.length < 50 && linkTextRatio(el, txt.length) > 0.85) continue;
                            }
                            collectedEls.push(el);
                            pushBlock(tag, txt);
                        }
                    }

                    extractSemantic(root);
                    if (totalChars < 120 && root !== document.body) {
                        root = document.body;
                        collected = [];
                        seenText = {};
                        totalChars = 0;
                        collectedEls = [];
                        extractSemantic(document.body);
                    }

                    if (totalChars < 160) {
                        var divNodes = root.querySelectorAll('div, section, dd, td');
                        for (var d = 0; d < divNodes.length; d++) {
                            var divEl = divNodes[d];
                            if (!isVisible(divEl) || isNoise(divEl, root) || hasCollectedAncestor(divEl)) continue;
                            var directText = '';
                            for (var k = 0; k < divEl.childNodes.length; k++) {
                                var ch = divEl.childNodes[k];
                                if (ch.nodeType === 3) {
                                    directText += ch.nodeValue || '';
                                } else if (ch.nodeType === 1 && ch.tagName === 'BR') {
                                    directText += '\n';
                                } else if (ch.nodeType === 1 && /^(SPAN|STRONG|B|EM|I|MARK|A|SMALL|CODE)$/.test(ch.tagName)) {
                                    directText += (ch.innerText || ch.textContent || '');
                                }
                            }
                            var parts = directText.split(/\n+/);
                            for (var p = 0; p < parts.length; p++) {
                                var seg = parts[p].replace(/\s+/g, ' ').trim();
                                if (seg.length >= 20) {
                                    pushBlock('p', seg);
                                }
                            }
                        }
                    }

                    if (totalChars < 80) {
                        var clone = (root || document.body).cloneNode(true);
                        var junk = clone.querySelectorAll('script, style, noscript, template, nav, footer, aside, svg, iframe, form, button');
                        for (var j = 0; j < junk.length; j++) {
                            if (junk[j].parentNode) junk[j].parentNode.removeChild(junk[j]);
                        }
                        var lines = (clone.textContent || '').split(/\n+/);
                        for (var l = 0; l < lines.length; l++) {
                            var line = lines[l].replace(/\s+/g, ' ').trim();
                            if (line.length >= 20) {
                                pushBlock('p', line);
                            }
                        }
                    }

                    if (totalChars < 60 || collected.length === 0) return 'EMPTY';

                    var title = escapeHtml((document.title || location.hostname || '').trim());
                    var overlay = document.createElement('div');
                    overlay.id = '__tylos_reader_overlay';
                    overlay.style.cssText = 'position:fixed;inset:0;z-index:2147483647;background:$bg;color:$fg;overflow-y:auto;-webkit-overflow-scrolling:touch;padding:24px 20px 110px;font-family:system-ui,-apple-system,sans-serif;';
                    overlay.innerHTML = '<div style="max-width:680px;margin:0 auto;">'
                        + '<h1 dir="auto" style="font-size:1.45em;line-height:1.35;margin:0 0 8px;">' + title + '</h1>'
                        + '<div dir="ltr" style="font-size:0.82em;color:$muted;margin-bottom:22px;word-break:break-all;">' + escapeHtml(location.hostname || '') + '</div>'
                        + collected.join('')
                        + '</div>';
                    document.documentElement.style.overflow = 'hidden';
                    document.body.appendChild(overlay);
                    return 'ON';
                } catch (e) {
                    return 'EMPTY';
                }
            })();
        """.trimIndent()
    }

    const val EXIT_READER_MODE_JS = """
        (function() {
            var existing = document.getElementById('__tylos_reader_overlay');
            if (existing) existing.remove();
            document.documentElement.style.overflow = '';
        })();
    """
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartContextSheet(
    target: WebLongPressTarget,
    onDownloadTurbo: (String) -> Unit,
    onOpenInBackgroundTab: (String) -> Unit,
    onOpenInNewTab: (String) -> Unit,
    onSaveImage: (String) -> Unit,
    onCopyCleanLink: (String) -> Unit,
    onShareCleanLink: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val primaryUrl = target.primaryUrl
    val cleanUrl = remember(primaryUrl) { BrowserUrlCleaner.clean(primaryUrl) }
    val linkUrl = target.linkUrl
    val imageUrl = target.imageUrl

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val host = normalizeHost(cleanUrl)
                Text(
                    text = BidiText.auto(target.title?.takeIf { it.isNotBlank() } ?: host.ifBlank { cleanUrl }),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = LatinText.url(cleanUrl),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Button(
                onClick = {
                    onDismiss()
                    onDownloadTurbo(primaryUrl)
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                DownloadArrowVectorIcon(
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.browser_context_download_turbo),
                    fontWeight = FontWeight.Bold
                )
            }

            if (!linkUrl.isNullOrBlank()) {
                ContextActionRow(
                    label = stringResource(R.string.browser_context_open_bg_tab),
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = null,
                            tint = primaryColor,
                            modifier = Modifier.size(20.dp)
                        )
                    },
                    onClick = {
                        onDismiss()
                        onOpenInBackgroundTab(linkUrl)
                    }
                )
                ContextActionRow(
                    label = stringResource(R.string.browser_context_open_new_tab),
                    icon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    },
                    onClick = {
                        onDismiss()
                        onOpenInNewTab(linkUrl)
                    }
                )
            }

            if (!imageUrl.isNullOrBlank() && imageUrl != linkUrl) {
                ContextActionRow(
                    label = stringResource(R.string.browser_context_save_image),
                    icon = {
                        DownloadArrowVectorIcon(
                            tint = primaryColor,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        onDismiss()
                        onSaveImage(imageUrl)
                    }
                )
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                modifier = Modifier.padding(vertical = 2.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        onCopyCleanLink(cleanUrl)
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                ) {
                    ClipboardVectorIcon(
                        tint = primaryColor,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.browser_context_copy_clean),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onShareCleanLink(cleanUrl)
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.browser_context_share_link),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun ContextActionRow(
    label: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.36f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            icon()
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

private enum class HarvesterCategoryFilter {
    ALL,
    VIDEO,
    AUDIO,
    ARCHIVE,
    APK,
    DOCUMENT,
    IMAGE
}

private fun harvesterCategoryLabelRes(filter: HarvesterCategoryFilter): Int = when (filter) {
    HarvesterCategoryFilter.ALL -> R.string.category_all
    HarvesterCategoryFilter.VIDEO -> R.string.category_videos
    HarvesterCategoryFilter.AUDIO -> R.string.category_audio
    HarvesterCategoryFilter.ARCHIVE -> R.string.category_archives
    HarvesterCategoryFilter.APK -> R.string.category_apks
    HarvesterCategoryFilter.DOCUMENT -> R.string.category_documents
    HarvesterCategoryFilter.IMAGE -> R.string.category_images
}

private fun kindDownloadPriority(kind: HarvestLinkKind): Int = when (kind) {
    HarvestLinkKind.ARCHIVE -> 6
    HarvestLinkKind.VIDEO -> 5
    HarvestLinkKind.AUDIO -> 4
    HarvestLinkKind.APK -> 4
    HarvestLinkKind.DOCUMENT -> 3
    HarvestLinkKind.IMAGE -> 1
    HarvestLinkKind.OTHER -> 0
}
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PageLinkHarvesterSheet(
    links: List<HarvestedPageLink>,
    existingDownloadUrls: Set<String> = emptySet(),
    probedSizes: Map<String, Long> = emptyMap(),
    isProbingSizes: Boolean = false,
    onSendToBulkDownload: (List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val locale = ContextLocale.of(context)
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val hasDirectFiles = remember(links) { links.any { it.isDirectFile } }
    var filesOnly by remember(links) { mutableStateOf(hasDirectFiles) }
    var selectedCategory by remember { mutableStateOf(HarvesterCategoryFilter.ALL) }
    var selectedExtension by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var showFilterSheet by remember { mutableStateOf(false) }

    val scopedLinks = remember(links, filesOnly) {
        if (filesOnly) links.filter { it.isDirectFile } else links
    }

    // Available categories and exact extensions in the current scope
    val availableCategories = remember(scopedLinks) {
        HarvesterCategoryFilter.entries.filter { cat ->
            cat == HarvesterCategoryFilter.ALL || scopedLinks.any { item ->
                when (cat) {
                    HarvesterCategoryFilter.VIDEO -> item.kind == HarvestLinkKind.VIDEO
                    HarvesterCategoryFilter.AUDIO -> item.kind == HarvestLinkKind.AUDIO
                    HarvesterCategoryFilter.ARCHIVE -> item.kind == HarvestLinkKind.ARCHIVE
                    HarvesterCategoryFilter.APK -> item.kind == HarvestLinkKind.APK
                    HarvesterCategoryFilter.DOCUMENT -> item.kind == HarvestLinkKind.DOCUMENT
                    HarvesterCategoryFilter.IMAGE -> item.kind == HarvestLinkKind.IMAGE
                    HarvesterCategoryFilter.ALL -> true
                }
            }
        }
    }

    val extensionCounts = remember(scopedLinks) {
        scopedLinks
            .filter { it.extension.isNotBlank() }
            .groupBy { it.extension.lowercase(Locale.US) }
            .map { (ext, group) -> Triple(ext, group.size, kindDownloadPriority(group.first().kind)) }
            .sortedWith(compareByDescending<Triple<String, Int, Int>> { it.third * 100 + it.second })
    }

    // Smart 3rd capsule suggestion: prioritize real downloadable formats (RAR, MP4, MP3, APK, ZIP...) over thumbnail images
    val smartSuggestedExt = remember(extensionCounts) {
        val highValue = extensionCounts.filter { it.third >= 3 }
        highValue.firstOrNull { it.second >= 2 }
            ?: highValue.firstOrNull()
            ?: extensionCounts.firstOrNull { it.second >= 2 }
    }

    val filteredLinks = remember(scopedLinks, selectedCategory, selectedExtension, searchQuery) {
        val q = searchQuery.trim()
        scopedLinks.filter { item ->
            val extOk = selectedExtension == null || item.extension.equals(selectedExtension, ignoreCase = true)
            val catOk = when (selectedCategory) {
                HarvesterCategoryFilter.ALL -> true
                HarvesterCategoryFilter.VIDEO -> item.kind == HarvestLinkKind.VIDEO
                HarvesterCategoryFilter.AUDIO -> item.kind == HarvestLinkKind.AUDIO
                HarvesterCategoryFilter.ARCHIVE -> item.kind == HarvestLinkKind.ARCHIVE
                HarvesterCategoryFilter.APK -> item.kind == HarvestLinkKind.APK
                HarvesterCategoryFilter.DOCUMENT -> item.kind == HarvestLinkKind.DOCUMENT
                HarvesterCategoryFilter.IMAGE -> item.kind == HarvestLinkKind.IMAGE
            }
            val queryOk = q.isEmpty() ||
                    item.label.contains(q, ignoreCase = true) ||
                    item.url.contains(q, ignoreCase = true)
            extOk && catOk && queryOk
        }
    }

    // Pre-select downloadable links that are NOT already in Tylos downloads
    var selectedUrls by remember(links, existingDownloadUrls) {
        mutableStateOf(
            links
                .filter { (if (hasDirectFiles) it.isDirectFile else true) && it.url !in existingDownloadUrls }
                .mapTo(LinkedHashSet()) { it.url }
        )
    }
    var lastSelectionAnchorUrl by remember(links) { mutableStateOf<String?>(null) }

    val selectedIndicesInFiltered = remember(filteredLinks, selectedUrls) {
        filteredLinks.mapIndexedNotNull { idx, item -> if (item.url in selectedUrls) idx else null }
    }
    val visibleSelectedCount = selectedIndicesInFiltered.size
    val allVisibleSelected = filteredLinks.isNotEmpty() && visibleSelectedCount == filteredLinks.size
    val hasRangeGap = remember(selectedIndicesInFiltered) {
        selectedIndicesInFiltered.size >= 2 &&
                (selectedIndicesInFiltered.last() - selectedIndicesInFiltered.first() + 1) > selectedIndicesInFiltered.size
    }

    fun selectRangeBetween(anchorUrl: String, targetUrl: String) {
        val aIdx = filteredLinks.indexOfFirst { it.url == anchorUrl }
        val bIdx = filteredLinks.indexOfFirst { it.url == targetUrl }
        if (aIdx >= 0 && bIdx >= 0) {
            val from = minOf(aIdx, bIdx)
            val to = maxOf(aIdx, bIdx)
            val rangeUrls = filteredLinks.subList(from, to + 1).map { it.url }
            selectedUrls = (selectedUrls + rangeUrls).toCollection(LinkedHashSet())
            lastSelectionAnchorUrl = targetUrl
        }
    }
    val hasActiveFilter = selectedExtension != null || selectedCategory != HarvesterCategoryFilter.ALL
    val chosenOrdered = remember(filteredLinks, selectedUrls) {
        filteredLinks.filter { it.url in selectedUrls }.map { it.url }
    }
    val selectedKnownSizes = remember(chosenOrdered, probedSizes) {
        chosenOrdered.mapNotNull { url -> probedSizes[url]?.takeIf { it > 0L } }
    }
    val selectedTotalBytes = remember(selectedKnownSizes) { selectedKnownSizes.sum() }
    val hasUnknownSelectedSize = chosenOrdered.size > selectedKnownSizes.size

    val dismissThresholdPx = with(density) { 96.dp.toPx() }
    val maxSheetHeight = (configuration.screenHeightDp * 0.86f).dp.coerceAtLeast(360.dp)
    var handleDragOffsetY by remember { mutableFloatStateOf(0f) }
    var isDraggingHandle by remember { mutableStateOf(false) }
    val animatedOffsetY by animateFloatAsState(
        targetValue = if (isDraggingHandle) handleDragOffsetY else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "harvester_handle_drag"
    )
    val sheetTranslationY = if (isDraggingHandle) handleDragOffsetY else animatedOffsetY

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.48f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                ),
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .graphicsLayer { translationY = sheetTranslationY }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                ) {
                    // Dedicated ~48dp top drag handle: ONLY dragging this handle dismisses the sheet.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .pointerInput(Unit) {
                                detectVerticalDragGestures(
                                    onDragStart = { isDraggingHandle = true },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        handleDragOffsetY = (handleDragOffsetY + dragAmount).coerceAtLeast(0f)
                                    },
                                    onDragCancel = {
                                        isDraggingHandle = false
                                        handleDragOffsetY = 0f
                                    },
                                    onDragEnd = {
                                        val shouldDismiss = handleDragOffsetY >= dismissThresholdPx
                                        isDraggingHandle = false
                                        if (shouldDismiss) {
                                            onDismiss()
                                        } else {
                                            handleDragOffsetY = 0f
                                        }
                                    }
                                )
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .width(46.dp)
                                .height(5.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF0A0A0A))
                                .border(
                                    width = 0.8.dp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                                    shape = CircleShape
                                )
                        )
                    }

                    // Pinned Header + Search + 3-Capsule Filter Row
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.browser_harvester_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = stringResource(
                                        R.string.browser_harvester_subtitle,
                                        LocaleNumbers.integer(locale).format(filteredLinks.size.toLong())
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (hasRangeGap) {
                                    FilledTonalIconButton(
                                        onClick = {
                                            val firstIdx = selectedIndicesInFiltered.first()
                                            val lastIdx = selectedIndicesInFiltered.last()
                                            val rangeUrls = filteredLinks.subList(firstIdx, lastIdx + 1).map { it.url }
                                            selectedUrls = (selectedUrls + rangeUrls).toCollection(LinkedHashSet())
                                            lastSelectionAnchorUrl = filteredLinks[lastIdx].url
                                        },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        HarvesterRangeSelectGlyph(
                                            color = primaryColor,
                                            size = 17.dp
                                        )
                                    }
                                }

                                TextButton(
                                    onClick = {
                                        if (allVisibleSelected) {
                                            val visibleSet = filteredLinks.map { it.url }.toSet()
                                            selectedUrls = (selectedUrls - visibleSet).toCollection(LinkedHashSet())
                                            lastSelectionAnchorUrl = null
                                        } else {
                                            selectedUrls = (selectedUrls + filteredLinks.map { it.url }).toCollection(LinkedHashSet())
                                            lastSelectionAnchorUrl = filteredLinks.lastOrNull()?.url
                                        }
                                    },
                                    enabled = filteredLinks.isNotEmpty()
                                ) {
                                    Text(
                                        stringResource(
                                            if (allVisibleSelected) R.string.browser_harvester_deselect
                                            else R.string.action_select_all
                                        )
                                    )
                                }
                            }
                        }

                        // Search bar
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(17.dp)
                                )
                                Box(
                                    modifier = Modifier.weight(1f),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (searchQuery.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.browser_harvester_search_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    BasicTextField(
                                        value = searchQuery,
                                        onValueChange = { searchQuery = it },
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodySmall.copy(
                                            color = MaterialTheme.colorScheme.onSurface
                                        ),
                                        cursorBrush = SolidColor(primaryColor),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = { searchQuery = "" },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(15.dp))
                                    }
                                }
                            }
                        }

                        // 3-Capsule Smart Filter Row: [All]  [Filter ▾]  [Smart Detected / Active Format]
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = !hasActiveFilter,
                                onClick = {
                                    selectedCategory = HarvesterCategoryFilter.ALL
                                    selectedExtension = null
                                },
                                shape = RoundedCornerShape(12.dp),
                                label = { Text(stringResource(R.string.category_all), maxLines = 1) }
                            )

                            Surface(
                                onClick = { showFilterSheet = true },
                                shape = RoundedCornerShape(12.dp),
                                color = if (hasActiveFilter || !filesOnly) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (hasActiveFilter || !filesOnly) primaryColor.copy(alpha = 0.5f)
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                ),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    HarvesterFilterSlidersGlyph(
                                        color = if (hasActiveFilter || !filesOnly) primaryColor
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        size = 14.dp
                                    )
                                    Text(
                                        text = stringResource(R.string.downloads_filter_chip),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (hasActiveFilter || !filesOnly) FontWeight.Bold else FontWeight.Medium,
                                        color = if (hasActiveFilter || !filesOnly) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1
                                    )
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = null,
                                        tint = if (hasActiveFilter || !filesOnly) primaryColor
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }

                            if (selectedExtension != null) {
                                val count = extensionCounts.firstOrNull { it.first.equals(selectedExtension, true) }?.second ?: filteredLinks.size
                                FilterChip(
                                    selected = true,
                                    onClick = { selectedExtension = null },
                                    shape = RoundedCornerShape(12.dp),
                                    label = {
                                        Text(
                                            text = BidiText.ltr(
                                                "${selectedExtension!!.uppercase(Locale.US)} (${LocaleNumbers.integer(locale).format(count.toLong())})"
                                            ),
                                            maxLines = 1
                                        )
                                    },
                                    trailingIcon = {
                                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                                    }
                                )
                            } else if (selectedCategory != HarvesterCategoryFilter.ALL) {
                                FilterChip(
                                    selected = true,
                                    onClick = { selectedCategory = HarvesterCategoryFilter.ALL },
                                    shape = RoundedCornerShape(12.dp),
                                    label = { Text(stringResource(harvesterCategoryLabelRes(selectedCategory)), maxLines = 1) },
                                    trailingIcon = {
                                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                                    }
                                )
                            } else if (smartSuggestedExt != null) {
                                val (ext, count, _) = smartSuggestedExt
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        selectedCategory = HarvesterCategoryFilter.ALL
                                        selectedExtension = ext
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    label = {
                                        Text(
                                            text = BidiText.ltr(
                                                "${ext.uppercase(Locale.US)} (${LocaleNumbers.integer(locale).format(count.toLong())})"
                                            ),
                                            maxLines = 1
                                        )
                                    }
                                )
                            }
                        }

                        if (isProbingSizes) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.dp)
                                    .clip(CircleShape)
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    // Independently scrolling list (zero nested-scroll interference with sheet dismiss)
                    if (filteredLinks.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .padding(horizontal = 18.dp, vertical = 28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.browser_harvester_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .padding(horizontal = 18.dp),
                            contentPadding = PaddingValues(bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(filteredLinks, key = { it.url }) { item ->
                                val checked = item.url in selectedUrls
                                val alreadyInDownloads = item.url in existingDownloadUrls
                                val itemSize = probedSizes[item.url]?.takeIf { it > 0L }
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (checked) {
                                        primaryColor.copy(alpha = 0.10f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.32f)
                                    },
                                    border = BorderStroke(
                                        1.dp,
                                        if (checked) primaryColor.copy(alpha = 0.45f)
                                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .combinedClickable(
                                            onClick = {
                                                if (checked) {
                                                    val next = (selectedUrls - item.url).toCollection(LinkedHashSet())
                                                    selectedUrls = next
                                                    if (lastSelectionAnchorUrl == item.url) {
                                                        lastSelectionAnchorUrl = next.lastOrNull()
                                                    }
                                                } else {
                                                    selectedUrls = (selectedUrls + item.url).toCollection(LinkedHashSet())
                                                    lastSelectionAnchorUrl = item.url
                                                }
                                            },
                                            onLongClick = {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                val anchor = lastSelectionAnchorUrl
                                                if (anchor != null && anchor != item.url && filteredLinks.any { it.url == anchor }) {
                                                    selectRangeBetween(anchor, item.url)
                                                } else {
                                                    selectedUrls = (selectedUrls + item.url).toCollection(LinkedHashSet())
                                                    lastSelectionAnchorUrl = item.url
                                                }
                                            }
                                        )
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = null
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = BidiText.auto(item.label),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = LatinText.url(item.url),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (alreadyInDownloads) {
                                                Text(
                                                    text = stringResource(R.string.browser_harvester_in_downloads),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.tertiary
                                                )
                                            }
                                        }
                                        Column(
                                            horizontalAlignment = Alignment.End,
                                            verticalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            if (item.extension.isNotBlank()) {
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = primaryColor.copy(alpha = 0.14f)
                                                ) {
                                                    Text(
                                                        text = BidiText.ltr(item.extension.uppercase(Locale.US)),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        color = primaryColor,
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                                    )
                                                }
                                            }
                                            if (itemSize != null) {
                                                Text(
                                                    text = ByteFormat.format(itemSize, locale),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Fixed Bottom Footer: Selected Count + Total Size + Send CTA
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = BidiText.ltr(
                                    "${LocaleNumbers.integer(locale).format(chosenOrdered.size.toLong())} / ${LocaleNumbers.integer(locale).format(filteredLinks.size.toLong())}"
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            val sizeSummary = when {
                                selectedTotalBytes > 0L && hasUnknownSelectedSize ->
                                    "≈ ${ByteFormat.format(selectedTotalBytes, locale)}"
                                selectedTotalBytes > 0L ->
                                    ByteFormat.format(selectedTotalBytes, locale)
                                isProbingSizes && chosenOrdered.isNotEmpty() -> "…"
                                else -> "—"
                            }
                            Text(
                                text = sizeSummary,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selectedTotalBytes > 0L) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Button(
                            onClick = {
                                onDismiss()
                                onSendToBulkDownload(chosenOrdered)
                            },
                            enabled = chosenOrdered.isNotEmpty(),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            DownloadArrowVectorIcon(
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    R.string.browser_harvester_send_bulk,
                                    LocaleNumbers.integer(locale).format(chosenOrdered.size.toLong())
                                ),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
    if (showFilterSheet) {
        HarvesterFilterSheet(
            filesOnly = filesOnly,
            availableCategories = availableCategories,
            selectedCategory = selectedCategory,
            extensionCounts = extensionCounts,
            selectedExtension = selectedExtension,
            onSetFilesOnly = { nextFilesOnly ->
                filesOnly = nextFilesOnly
                selectedCategory = HarvesterCategoryFilter.ALL
                selectedExtension = null
            },
            onSelectCategory = { cat ->
                selectedCategory = cat
                selectedExtension = null
            },
            onSelectExtension = { ext ->
                selectedExtension = if (selectedExtension.equals(ext, true)) null else ext
                if (selectedExtension != null) {
                    selectedCategory = HarvesterCategoryFilter.ALL
                }
            },
            onReset = {
                filesOnly = hasDirectFiles
                selectedCategory = HarvesterCategoryFilter.ALL
                selectedExtension = null
            },
            onDismiss = { showFilterSheet = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun HarvesterFilterSheet(
    filesOnly: Boolean,
    availableCategories: List<HarvesterCategoryFilter>,
    selectedCategory: HarvesterCategoryFilter,
    extensionCounts: List<Triple<String, Int, Int>>,
    selectedExtension: String?,
    onSetFilesOnly: (Boolean) -> Unit,
    onSelectCategory: (HarvesterCategoryFilter) -> Unit,
    onSelectExtension: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.browser_harvester_filter_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold
                )
                TextButton(onClick = onReset) {
                    Text(stringResource(R.string.action_reset))
                }
            }

            // 1. Scope (Downloadable files only vs All links)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.browser_harvester_filter_scope),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = filesOnly,
                        onClick = { onSetFilesOnly(true) },
                        shape = RoundedCornerShape(12.dp),
                        label = { Text(stringResource(R.string.browser_harvester_files_only)) }
                    )
                    FilterChip(
                        selected = !filesOnly,
                        onClick = { onSetFilesOnly(false) },
                        shape = RoundedCornerShape(12.dp),
                        label = { Text(stringResource(R.string.browser_harvester_all_links)) }
                    )
                }
            }

            // 2. Category Filters (only categories present on page)
            if (availableCategories.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.downloads_filter_category),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        availableCategories.forEach { cat ->
                            FilterChip(
                                selected = selectedCategory == cat && selectedExtension == null,
                                onClick = { onSelectCategory(cat) },
                                shape = RoundedCornerShape(12.dp),
                                label = { Text(stringResource(harvesterCategoryLabelRes(cat))) }
                            )
                        }
                    }
                }
            }

            // 3. Exact Dynamic Formats found on this page (e.g. RAR, ZIP, MP4, MP3, APK...)
            if (extensionCounts.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.browser_harvester_filter_format),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        extensionCounts.take(12).forEach { (ext, count, _) ->
                            FilterChip(
                                selected = selectedExtension.equals(ext, ignoreCase = true),
                                onClick = { onSelectExtension(ext) },
                                shape = RoundedCornerShape(12.dp),
                                label = {
                                    Text(
                                        BidiText.ltr(
                                            "${ext.uppercase(Locale.US)} (${LocaleNumbers.integer(locale).format(count.toLong())})"
                                        )
                                    )
                                }
                            )
                        }
                    }
                }
            }

            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                Text(stringResource(R.string.action_apply), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun HarvesterFilterSlidersGlyph(color: Color, size: Dp = 15.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = 1.7.dp.toPx()
        drawLine(color, Offset(w * 0.12f, h * 0.28f), Offset(w * 0.88f, h * 0.28f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.12f, h * 0.72f), Offset(w * 0.88f, h * 0.72f), strokeWidth = sw, cap = StrokeCap.Round)
        drawCircle(color, radius = w * 0.13f, center = Offset(w * 0.35f, h * 0.28f))
        drawCircle(color, radius = w * 0.13f, center = Offset(w * 0.67f, h * 0.72f))
    }
}

@Composable
private fun HarvesterRangeSelectGlyph(color: Color, size: Dp = 17.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = 1.9.dp.toPx()
        drawLine(color, Offset(w * 0.18f, h * 0.18f), Offset(w * 0.82f, h * 0.18f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.18f, h * 0.82f), Offset(w * 0.82f, h * 0.82f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.50f, h * 0.28f), Offset(w * 0.50f, h * 0.72f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.34f, h * 0.42f), Offset(w * 0.50f, h * 0.26f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.66f, h * 0.42f), Offset(w * 0.50f, h * 0.26f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.34f, h * 0.58f), Offset(w * 0.50f, h * 0.74f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.66f, h * 0.58f), Offset(w * 0.50f, h * 0.74f), strokeWidth = sw, cap = StrokeCap.Round)
    }
}