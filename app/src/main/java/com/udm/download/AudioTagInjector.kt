package com.udm.download

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import com.udm.common.AppDispatchers
import com.udm.common.RedactingLogger
import com.udm.network.AllowHttpTag
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

@Singleton
class AudioTagInjector @Inject constructor(
    private val httpClient: OkHttpClient,
    private val dispatchers: AppDispatchers
) {
    companion object {
        private const val TAG = "AudioTag"
        private const val MAX_ARTWORK_DIM = 600
        private const val MAX_RAW_ARTWORK_BYTES = 4 * 1024 * 1024
        private const val MAX_MOOV_BYTES = 8 * 1024 * 1024
        private const val MAX_PENDING_ENTRIES = 64
    }
    data class InjectResult(
        val injected: Boolean,
        val reason: String,
        val outputFile: File? = null
    )

    data class PendingArtwork(
        val artworkUrls: List<String>,
        val title: String?,
        val referer: String?,
        val userAgent: String?,
        val createdAt: Long = System.currentTimeMillis()
    )

    private val pendingByUrl = ConcurrentHashMap<String, PendingArtwork>()

    fun registerPendingArtwork(
        mediaUrl: String,
        artworkUrl: String?,
        title: String?,
        referer: String?,
        userAgent: String?,
        extraArtworkUrls: List<String> = emptyList()
    ) {
        val key = normalizeKey(mediaUrl)
        if (key.isBlank()) return

        val candidates = LinkedHashSet<String>()
        val rawList = buildList {
            if (!artworkUrl.isNullOrBlank()) add(artworkUrl)
            addAll(extraArtworkUrls)
        }
        for (raw in rawList) {
            val u = raw.trim()
            if (!(u.startsWith("http://", true) || u.startsWith("https://", true))) continue
            val lower = u.lowercase(Locale.US)
            if (lower.contains(".svg")) continue
            candidates.add(u)
            // SoundCloud & similar CDNs always host a standard .jpg alongside .avif/.webp
            val baseNoQuery = u.substringBefore('?')
            val queryPart = if (u.contains('?')) "?" + u.substringAfter('?') else ""
            if (baseNoQuery.endsWith(".avif", true)) {
                candidates.add(baseNoQuery.dropLast(5) + ".jpg" + queryPart)
            } else if (baseNoQuery.endsWith(".webp", true) && lower.contains("sndcdn")) {
                candidates.add(baseNoQuery.dropLast(5) + ".jpg" + queryPart)
            }
        }

        if (pendingByUrl.size >= MAX_PENDING_ENTRIES) {
            val oldest = pendingByUrl.entries.minByOrNull { it.value.createdAt }?.key
            if (oldest != null) pendingByUrl.remove(oldest)
        }
        pendingByUrl[key] = PendingArtwork(
            artworkUrls = candidates.toList(),
            title = title?.trim()?.takeIf { it.isNotBlank() },
            referer = referer,
            userAgent = userAgent
        )
    }

    fun clearPending(primaryUrl: String, finalUrl: String? = null) {
        pendingByUrl.remove(normalizeKey(primaryUrl))
        if (!finalUrl.isNullOrBlank()) {
            pendingByUrl.remove(normalizeKey(finalUrl))
        }
    }
    suspend fun injectIfEligible(
        stagingFile: File,
        primaryUrl: String,
        finalUrl: String?,
        fileName: String,
        mimeType: String?,
        preserveOriginal: Boolean = false
    ): InjectResult = withContext(dispatchers.io) {
        if (!stagingFile.exists() || stagingFile.length() <= 0L) {
            return@withContext InjectResult(false, "skip_file_missing")
        }

        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        val isMp3 = fileName.endsWith(".mp3", ignoreCase = true) || cleanMime == "audio/mpeg"
        val isMp4Family = fileName.endsWith(".m4a", ignoreCase = true) ||
                fileName.endsWith(".mp4", ignoreCase = true) ||
                cleanMime == "audio/mp4" ||
                cleanMime == "video/mp4"

        if (!isMp3 && !isMp4Family) {
            return@withContext InjectResult(false, "skip_ext:$fileName($cleanMime)")
        }

        val pending = pendingByUrl.remove(normalizeKey(primaryUrl))
            ?: finalUrl?.let { pendingByUrl.remove(normalizeKey(it)) }
            ?: return@withContext InjectResult(false, "skip_no_pending")

        if (pending.artworkUrls.isEmpty()) {
            return@withContext InjectResult(false, "skip_no_artwork_url")
        }

        if (isMp3) {
            injectIntoMp3(stagingFile, pending, fileName, preserveOriginal)
        } else {
            injectIntoAudioMp4(stagingFile, pending, fileName, preserveOriginal)
        }
    }
    private fun injectIntoMp3(
        stagingFile: File,
        pending: PendingArtwork,
        fileName: String,
        preserveOriginal: Boolean
    ): InjectResult {
        if (hasExistingApicFrame(stagingFile)) {
            return InjectResult(false, "skip_mp3_has_cover")
        }
        val (jpegBytes, coverErr) = downloadAndCompressCover(pending)
        if (jpegBytes == null) {
            return InjectResult(false, "skip_cover_dl:$coverErr")
        }
        val cleanTitle = cleanTrackTitle(pending.title, fileName)
        val tagBytes = buildId3v23Tag(title = cleanTitle, jpegCover = jpegBytes)

        val tempFile = File(stagingFile.parentFile, "${stagingFile.name}.id3tmp")
        return try {
            val skipExistingHeaderBytes = existingId3SkipOffset(stagingFile)
            FileOutputStream(tempFile).use { out ->
                out.write(tagBytes)
                FileInputStream(stagingFile).use { input ->
                    if (skipExistingHeaderBytes > 0L) {
                        skipExactBytes(input, skipExistingHeaderBytes)
                    }
                    copyStream(input, out)
                }
                out.flush()
            }
            if (preserveOriginal) {
                InjectResult(true, "ok_mp3_${jpegBytes.size}B", outputFile = tempFile)
            } else {
                replaceStagingFile(stagingFile, tempFile)
                InjectResult(true, "ok_mp3_${jpegBytes.size}B", outputFile = stagingFile)
            }
        } catch (e: Exception) {
            RedactingLogger.w(TAG, "ID3 cover injection skipped: ${e.javaClass.simpleName}")
            runCatching { tempFile.delete() }
            InjectResult(false, "skip_mp3_err:${e.javaClass.simpleName}")
        }
    }

    // ==================== M4A / Audio-Only MP4 (ISO BMFF covr atom) ====================

    private data class Mp4BoxInfo(
        val type: String,
        val offset: Long,
        val size: Long,
        val headerSize: Int
    )
    private fun injectIntoAudioMp4(
        stagingFile: File,
        pending: PendingArtwork,
        fileName: String,
        preserveOriginal: Boolean
    ): InjectResult {
        val fileLen = stagingFile.length()
        if (fileLen < 32L) return InjectResult(false, "skip_mp4_tiny")

        val topBoxes = readTopLevelBoxes(stagingFile, fileLen)
            ?: return InjectResult(false, "skip_mp4_boxes_invalid")
        val moovBox = topBoxes.firstOrNull { it.type == "moov" }
            ?: return InjectResult(false, "skip_mp4_no_moov")
        if (moovBox.headerSize != 8 || moovBox.size <= 8L || moovBox.size > MAX_MOOV_BYTES) {
            return InjectResult(false, "skip_mp4_moov_hdr_${moovBox.headerSize}_${moovBox.size}")
        }

        val firstMoof = topBoxes.firstOrNull { it.type == "moof" }
        if (firstMoof != null && moofUsesAbsoluteBaseOffset(stagingFile, firstMoof)) {
            return InjectResult(false, "skip_mp4_abs_moof")
        }

        val oldMoovBytes = ByteArray(moovBox.size.toInt())
        RandomAccessFile(stagingFile, "r").use { raf ->
            raf.seek(moovBox.offset)
            raf.readFully(oldMoovBytes)
        }

        val handlers = collectHandlerTypes(oldMoovBytes, 8, oldMoovBytes.size)
        if ("vide" in handlers || "soun" !in handlers) {
            return InjectResult(false, "skip_mp4_handlers:${handlers.joinToString(",")}")
        }
        if (containsChildBox(oldMoovBytes, 8, oldMoovBytes.size, "covr")) {
            return InjectResult(false, "skip_mp4_has_covr")
        }

        val (jpegBytes, coverErr) = downloadAndCompressCover(pending)
        if (jpegBytes == null) {
            return InjectResult(false, "skip_cover_dl:$coverErr")
        }
        val cleanTitle = cleanTrackTitle(pending.title, fileName)
        val udtaBox = buildMp4UdtaBox(title = cleanTitle, jpegCover = jpegBytes)

        val rebuiltChildren = ByteArrayOutputStream(oldMoovBytes.size + udtaBox.size)
        var cursor = 8
        while (cursor + 8 <= oldMoovBytes.size) {
            val childSize = readUInt32(oldMoovBytes, cursor).toInt()
            val childType = readFourCc(oldMoovBytes, cursor + 4)
            if (childSize < 8 || cursor + childSize > oldMoovBytes.size) {
                return InjectResult(false, "skip_mp4_child_invalid")
            }
            if (childType != "udta") {
                rebuiltChildren.write(oldMoovBytes, cursor, childSize)
            }
            cursor += childSize
        }
        rebuiltChildren.write(udtaBox)

        val newMoovContent = rebuiltChildren.toByteArray()
        val newMoovSize = 8 + newMoovContent.size
        val newMoovBytes = ByteArray(newMoovSize)
        writeUInt32(newMoovBytes, 0, newMoovSize.toLong())
        writeFourCc(newMoovBytes, 4, "moov")
        System.arraycopy(newMoovContent, 0, newMoovBytes, 8, newMoovContent.size)

        val oldMoovEnd = moovBox.offset + moovBox.size
        val delta = newMoovSize.toLong() - moovBox.size

        if (delta != 0L && oldMoovEnd < fileLen) {
            if (!patchChunkOffsets(newMoovBytes, 8, newMoovBytes.size, oldMoovEnd, delta)) {
                return InjectResult(false, "skip_mp4_patch_stco_failed")
            }
        }

        val tempFile = File(stagingFile.parentFile, "${stagingFile.name}.mp4tmp")
        return try {
            FileOutputStream(tempFile).use { out ->
                FileInputStream(stagingFile).use { input ->
                    copyExactBytes(input, out, moovBox.offset)
                    out.write(newMoovBytes)
                    skipExactBytes(input, moovBox.size)
                    copyStream(input, out)
                }
                out.flush()
            }
            val boxSummary = topBoxes.take(5).joinToString(",") { it.type }
            if (preserveOriginal) {
                InjectResult(true, "ok_mp4_${jpegBytes.size}B($boxSummary)", outputFile = tempFile)
            } else {
                replaceStagingFile(stagingFile, tempFile)
                InjectResult(true, "ok_mp4_${jpegBytes.size}B($boxSummary)", outputFile = stagingFile)
            }
        } catch (e: Exception) {
            RedactingLogger.w(TAG, "MP4 cover injection skipped: ${e.javaClass.simpleName}")
            runCatching { tempFile.delete() }
            InjectResult(false, "skip_mp4_err:${e.javaClass.simpleName}")
        }
    }

    private fun readTopLevelBoxes(file: File, fileLen: Long): List<Mp4BoxInfo>? = runCatching {
        val boxes = mutableListOf<Mp4BoxInfo>()
        RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            val hdr = ByteArray(8)
            val ext = ByteArray(8)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                raf.readFully(hdr)
                val size32 = readUInt32(hdr, 0)
                val type = readFourCc(hdr, 4)
                val (boxSize, hdrSize) = when (size32) {
                    0L -> (fileLen - pos) to 8
                    1L -> {
                        if (pos + 16L > fileLen) return@use null
                        raf.readFully(ext)
                        readInt64(ext, 0) to 16
                    }
                    else -> size32 to 8
                }
                if (boxSize < hdrSize || pos + boxSize > fileLen) return@use null
                boxes.add(Mp4BoxInfo(type, pos, boxSize, hdrSize))
                pos += boxSize
            }
        }
        boxes
    }.getOrNull()

    private fun moofUsesAbsoluteBaseOffset(file: File, moof: Mp4BoxInfo): Boolean = runCatching {
        val len = moof.size.coerceAtMost(256 * 1024L).toInt()
        val buf = ByteArray(len)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(moof.offset)
            raf.readFully(buf)
        }
        var pos = moof.headerSize
        while (pos + 8 <= len) {
            val sz = readUInt32(buf, pos).toInt()
            val tp = readFourCc(buf, pos + 4)
            if (sz < 8 || pos + sz > len) break
            if (tp == "traf") {
                var tPos = pos + 8
                val tEnd = pos + sz
                while (tPos + 12 <= tEnd) {
                    val tSz = readUInt32(buf, tPos).toInt()
                    val tTp = readFourCc(buf, tPos + 4)
                    if (tSz < 8 || tPos + tSz > tEnd) break
                    if (tTp == "tfhd") {
                        val flags = ((buf[tPos + 9].toInt() and 0xFF) shl 16) or
                                ((buf[tPos + 10].toInt() and 0xFF) shl 8) or
                                (buf[tPos + 11].toInt() and 0xFF)
                        if ((flags and 0x000001) != 0) return@runCatching true
                    }
                    tPos += tSz
                }
            }
            pos += sz
        }
        false
    }.getOrDefault(true)

    private fun collectHandlerTypes(buf: ByteArray, start: Int, end: Int): Set<String> {
        val found = HashSet<String>()
        var pos = start
        while (pos + 8 <= end) {
            val sz = readUInt32(buf, pos).toInt()
            val tp = readFourCc(buf, pos + 4)
            if (sz < 8 || pos + sz > end) break
            when (tp) {
                "trak", "mdia" -> found.addAll(collectHandlerTypes(buf, pos + 8, pos + sz))
                "hdlr" -> {
                    if (pos + 20 <= pos + sz) {
                        found.add(readFourCc(buf, pos + 16))
                    }
                }
            }
            pos += sz
        }
        return found
    }

    private fun containsChildBox(buf: ByteArray, start: Int, end: Int, targetType: String): Boolean {
        var pos = start
        while (pos + 8 <= end) {
            val sz = readUInt32(buf, pos).toInt()
            val tp = readFourCc(buf, pos + 4)
            if (sz < 8 || pos + sz > end) break
            if (tp == targetType) return true
            when (tp) {
                "udta", "ilst" -> if (containsChildBox(buf, pos + 8, pos + sz, targetType)) return true
                "meta" -> if (pos + 12 <= pos + sz && containsChildBox(buf, pos + 12, pos + sz, targetType)) return true
            }
            pos += sz
        }
        return false
    }

    private fun patchChunkOffsets(
        buf: ByteArray,
        start: Int,
        end: Int,
        minOffsetToShift: Long,
        delta: Long
    ): Boolean {
        var pos = start
        while (pos + 8 <= end) {
            val sz = readUInt32(buf, pos).toInt()
            val tp = readFourCc(buf, pos + 4)
            if (sz < 8 || pos + sz > end) return false
            when (tp) {
                "trak", "mdia", "minf", "stbl" -> {
                    if (!patchChunkOffsets(buf, pos + 8, pos + sz, minOffsetToShift, delta)) return false
                }
                "stco" -> {
                    if (pos + 16 > pos + sz) return false
                    val count = readUInt32(buf, pos + 12).toInt()
                    val entriesStart = pos + 16
                    if (entriesStart + count * 4 > pos + sz) return false
                    for (i in 0 until count) {
                        val offPos = entriesStart + i * 4
                        val oldOff = readUInt32(buf, offPos)
                        if (oldOff >= minOffsetToShift) {
                            val newOff = oldOff + delta
                            if (newOff < 0L || newOff > 0xFFFFFFFFL) return false
                            writeUInt32(buf, offPos, newOff)
                        }
                    }
                }
                "co64" -> {
                    if (pos + 16 > pos + sz) return false
                    val count = readUInt32(buf, pos + 12).toInt()
                    val entriesStart = pos + 16
                    if (entriesStart + count * 8 > pos + sz) return false
                    for (i in 0 until count) {
                        val offPos = entriesStart + i * 8
                        val oldOff = readInt64(buf, offPos)
                        if (oldOff >= minOffsetToShift) {
                            val newOff = oldOff + delta
                            if (newOff < 0L) return false
                            writeInt64(buf, offPos, newOff)
                        }
                    }
                }
            }
            pos += sz
        }
        return true
    }

    private fun buildMp4UdtaBox(title: String, jpegCover: ByteArray): ByteArray {
        val hdlrPayload = ByteArrayOutputStream(25).apply {
            write(byteArrayOf(0, 0, 0, 0))
            write(byteArrayOf(0, 0, 0, 0))
            write("mdir".toByteArray(Charsets.US_ASCII))
            write("appl".toByteArray(Charsets.US_ASCII))
            write(ByteArray(8))
            write(0x00)
        }.toByteArray()
        val hdlrBox = wrapMp4Box("hdlr", hdlrPayload)

        val ilstBody = ByteArrayOutputStream()
        if (title.isNotBlank()) {
            val titleBytes = title.toByteArray(Charsets.UTF_8)
            val namDataPayload = ByteArrayOutputStream(8 + titleBytes.size).apply {
                write(byteArrayOf(0, 0, 0, 1))
                write(byteArrayOf(0, 0, 0, 0))
                write(titleBytes)
            }.toByteArray()
            val namDataBox = wrapMp4Box("data", namDataPayload)
            ilstBody.write(wrapMp4BoxBytes(byteArrayOf(0xA9.toByte(), 'n'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte()), namDataBox))
        }

        val covrDataPayload = ByteArrayOutputStream(8 + jpegCover.size).apply {
            write(byteArrayOf(0, 0, 0, 13))
            write(byteArrayOf(0, 0, 0, 0))
            write(jpegCover)
        }.toByteArray()
        val covrDataBox = wrapMp4Box("data", covrDataPayload)
        ilstBody.write(wrapMp4Box("covr", covrDataBox))

        val ilstBox = wrapMp4Box("ilst", ilstBody.toByteArray())

        val metaPayload = ByteArrayOutputStream(4 + hdlrBox.size + ilstBox.size).apply {
            write(byteArrayOf(0, 0, 0, 0))
            write(hdlrBox)
            write(ilstBox)
        }.toByteArray()
        val metaBox = wrapMp4Box("meta", metaPayload)

        return wrapMp4Box("udta", metaBox)
    }

    private fun wrapMp4Box(type: String, payload: ByteArray): ByteArray =
        wrapMp4BoxBytes(type.toByteArray(Charsets.US_ASCII), payload)

    private fun wrapMp4BoxBytes(typeBytes: ByteArray, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArray(total)
        writeUInt32(out, 0, total.toLong())
        System.arraycopy(typeBytes, 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    // ==================== Cover Download & Multi-Format Decode ====================

    private fun downloadAndCompressCover(pending: PendingArtwork): Pair<ByteArray?, String> {
        var lastError = "empty_list"
        for (url in pending.artworkUrls) {
            val (jpeg, err) = tryDownloadSingleCover(url, pending.referer, pending.userAgent)
            if (jpeg != null) return jpeg to "ok"
            lastError = err
        }
        return null to lastError
    }

    private fun tryDownloadSingleCover(
        url: String,
        referer: String?,
        userAgent: String?
    ): Pair<ByteArray?, String> {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "image/jpeg, image/png, image/webp;q=0.9, image/*;q=0.5")
                .tag(AllowHttpTag::class.java, AllowHttpTag(true))
            userAgent?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("User-Agent", it) }
            referer?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Referer", it) }

            var httpCode = 0
            var respMime = ""
            val rawBytes = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                httpCode = resp.code
                respMime = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
                if (!resp.isSuccessful) return@use null
                if (respMime.startsWith("text/") || respMime.contains("svg") || respMime.contains("html")) {
                    return@use null
                }
                val bytes = resp.body?.bytes() ?: return@use null
                if (bytes.isEmpty() || bytes.size > MAX_RAW_ARTWORK_BYTES) return@use null
                bytes
            } ?: return null to "http_${httpCode}($respMime)"

            val decoded = decodeBitmapAnyFormat(rawBytes)
                ?: return null to "decode_0($respMime,${rawBytes.size}B)"

            val largest = max(decoded.width, decoded.height)
            val scaled = if (largest > MAX_ARTWORK_DIM) {
                val ratio = MAX_ARTWORK_DIM.toFloat() / largest.toFloat()
                val w = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val h = (decoded.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, w, h, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
            scaled.recycle()
            val result = out.toByteArray().takeIf { it.isNotEmpty() }
            if (result != null) result to "ok" else null to "compress_empty"
        } catch (e: Exception) {
            null to e.javaClass.simpleName
        }
    }

    private fun decodeBitmapAnyFormat(rawBytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW > 0 && rawH > 0) {
            var sampleSize = 1
            while ((rawW / sampleSize) > MAX_ARTWORK_DIM * 2 || (rawH / sampleSize) > MAX_ARTWORK_DIM * 2) {
                sampleSize *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                rawBytes,
                0,
                rawBytes.size,
                BitmapFactory.Options().apply { inSampleSize = sampleSize }
            )
            if (decoded != null) return decoded
        }

        // Fallback to Android ImageDecoder (API 28+) for AVIF / HEIF / modern WebP
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(rawBytes))
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    val largest = max(w, h)
                    if (largest > MAX_ARTWORK_DIM && largest > 0) {
                        val ratio = MAX_ARTWORK_DIM.toFloat() / largest.toFloat()
                        decoder.setTargetSize(
                            (w * ratio).toInt().coerceAtLeast(1),
                            (h * ratio).toInt().coerceAtLeast(1)
                        )
                    }
                }
            }.getOrNull()
        }
        return null
    }

    // ==================== ID3 & Byte Helpers ====================

    private fun buildId3v23Tag(title: String, jpegCover: ByteArray): ByteArray {
        val framesOut = ByteArrayOutputStream()
        if (title.isNotBlank()) {
            val tit2Payload = ByteArrayOutputStream().apply {
                write(0x01)
                write(0xFF)
                write(0xFE)
                write(title.toByteArray(Charsets.UTF_16LE))
            }.toByteArray()
            writeId3v23Frame(framesOut, "TIT2", tit2Payload)
        }
        val apicPayload = ByteArrayOutputStream().apply {
            write(0x00)
            write("image/jpeg".toByteArray(Charsets.US_ASCII))
            write(0x00)
            write(0x03)
            write(0x00)
            write(jpegCover)
        }.toByteArray()
        writeId3v23Frame(framesOut, "APIC", apicPayload)

        val framesBytes = framesOut.toByteArray()
        val payloadSize = framesBytes.size
        return ByteArrayOutputStream(10 + payloadSize).apply {
            write('I'.code)
            write('D'.code)
            write('3'.code)
            write(0x03)
            write(0x00)
            write(0x00)
            write((payloadSize ushr 21) and 0x7F)
            write((payloadSize ushr 14) and 0x7F)
            write((payloadSize ushr 7) and 0x7F)
            write(payloadSize and 0x7F)
            write(framesBytes)
        }.toByteArray()
    }

    private fun writeId3v23Frame(out: ByteArrayOutputStream, frameId: String, payload: ByteArray) {
        val size = payload.size
        out.write(frameId.toByteArray(Charsets.US_ASCII))
        out.write((size ushr 24) and 0xFF)
        out.write((size ushr 16) and 0xFF)
        out.write((size ushr 8) and 0xFF)
        out.write(size and 0xFF)
        out.write(0x00)
        out.write(0x00)
        out.write(payload)
    }

    private fun hasExistingApicFrame(file: File): Boolean = runCatching {
        val header = ByteArray(10)
        FileInputStream(file).use { input ->
            if (input.read(header) != 10) return@runCatching false
            if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) {
                return@runCatching false
            }
            val tagSize = decodeSyncsafe(header, 6).coerceAtMost(512 * 1024)
            if (tagSize <= 0) return@runCatching false
            val body = ByteArray(tagSize)
            val read = input.read(body)
            if (read <= 4) return@runCatching false
            val marker = "APIC".toByteArray(Charsets.US_ASCII)
            for (i in 0..(read - 4)) {
                if (body[i] == marker[0] &&
                    body[i + 1] == marker[1] &&
                    body[i + 2] == marker[2] &&
                    body[i + 3] == marker[3]
                ) {
                    return@runCatching true
                }
            }
            false
        }
    }.getOrDefault(false)

    private fun existingId3SkipOffset(file: File): Long = runCatching {
        val header = ByteArray(10)
        FileInputStream(file).use { input ->
            if (input.read(header) != 10) return@runCatching 0L
            if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) {
                return@runCatching 0L
            }
            val flags = header[5].toInt() and 0xFF
            val footerBytes = if ((flags and 0x10) != 0) 10L else 0L
            10L + decodeSyncsafe(header, 6).toLong() + footerBytes
        }
    }.getOrDefault(0L)

    private fun decodeSyncsafe(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0x7F) shl 21) or
                ((buf[offset + 1].toInt() and 0x7F) shl 14) or
                ((buf[offset + 2].toInt() and 0x7F) shl 7) or
                (buf[offset + 3].toInt() and 0x7F)

    private fun replaceStagingFile(stagingFile: File, tempFile: File): Boolean {
        return if (stagingFile.delete() && tempFile.renameTo(stagingFile)) {
            true
        } else {
            tempFile.copyTo(stagingFile, overwrite = true)
            tempFile.delete()
            true
        }
    }

    private fun copyStream(input: FileInputStream, out: FileOutputStream) {
        val buf = ByteArray(32 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            out.write(buf, 0, read)
        }
    }

    private fun copyExactBytes(input: FileInputStream, out: FileOutputStream, total: Long) {
        val buf = ByteArray(32 * 1024)
        var remaining = total
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, toRead)
            if (read == -1) break
            out.write(buf, 0, read)
            remaining -= read
        }
    }

    private fun skipExactBytes(input: FileInputStream, total: Long) {
        var remaining = total
        val discard = ByteArray(16 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (read == -1) break
                remaining -= read
            }
        }
    }

    private fun readUInt32(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFF) shl 24) or
                ((buf[off + 1].toLong() and 0xFF) shl 16) or
                ((buf[off + 2].toLong() and 0xFF) shl 8) or
                (buf[off + 3].toLong() and 0xFF)

    private fun writeUInt32(buf: ByteArray, off: Int, value: Long) {
        buf[off] = ((value ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 3] = (value and 0xFF).toByte()
    }

    private fun readInt64(buf: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (buf[off + i].toLong() and 0xFF)
        }
        return v
    }

    private fun writeInt64(buf: ByteArray, off: Int, value: Long) {
        for (i in 0 until 8) {
            buf[off + i] = ((value ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
    }

    private fun readFourCc(buf: ByteArray, off: Int): String =
        String(buf, off, 4, Charsets.US_ASCII)

    private fun writeFourCc(buf: ByteArray, off: Int, fourCc: String) {
        for (i in 0 until 4) {
            buf[off + i] = fourCc[i].code.toByte()
        }
    }

    private fun cleanTrackTitle(suggested: String?, fileName: String): String {
        val raw = suggested?.takeIf { it.isNotBlank() } ?: fileName
        val noExt = raw.substringBeforeLast('.', raw).trim()
        return noExt
            .removePrefix("Stream ")
            .replace(Regex("""\s*\|\s*Listen online.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { noExt }
    }

    private fun normalizeKey(url: String): String =
        url.trim().substringBefore('#').lowercase(Locale.US)
}
