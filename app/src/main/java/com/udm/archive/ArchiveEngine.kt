package com.udm.archive

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.udm.common.AppDispatchers
import com.udm.common.AppError
import com.udm.common.AppResult
import com.udm.common.DuplicatePolicy
import com.udm.common.ErrorClass
import com.udm.common.RedactingLogger
import com.udm.data.DownloadEntity
import com.udm.storage.FileNameSanitizer
import com.udm.storage.StagingManager
import com.udm.storage.StorageSpaceChecker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.UnsupportedZipFeatureException
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ArchiveEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val spaceChecker: StorageSpaceChecker,
    private val stagingManager: StagingManager,
    private val dispatchers: AppDispatchers
) {
    companion object {
        private const val TAG = "ArchiveEngine"
        private const val COPY_BUFFER_BYTES = 64 * 1024
        private const val MAGIC_HEADER_BYTES = 512
        private const val MAX_ARCHIVE_ENTRIES = 50_000
        private const val MAX_PATH_DEPTH = 32
        private const val PROGRESS_EMIT_INTERVAL_MS = 80L
        private const val RUNTIME_SPACE_CHECK_STEP_BYTES = 16L * 1024L * 1024L
        private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:.*")
    }

    suspend fun resolveSource(item: DownloadEntity): ArchiveSource? = withContext(dispatchers.io) {
        item.publishTargetUri?.let { raw ->
            val parsed = runCatching { Uri.parse(raw) }.getOrNull()
            if (parsed != null) {
                if (parsed.scheme == "file") {
                    val f = parsed.path?.let { File(it) }
                    if (f != null && f.exists() && f.isFile) {
                        return@withContext ArchiveSource(
                            uriString = Uri.fromFile(f).toString(),
                            displayName = item.fileName,
                            sizeBytes = f.length(),
                            mimeType = item.mimeType,
                            downloadId = item.id,
                            category = item.category
                        )
                    }
                } else {
                    val doc = runCatching { DocumentFile.fromSingleUri(context, parsed) }.getOrNull()
                    if (doc != null && doc.exists() && doc.canRead()) {
                        val size = doc.length().takeIf { it > 0L } ?: item.totalBytes ?: item.downloadedBytes
                        return@withContext ArchiveSource(
                            uriString = raw,
                            displayName = item.fileName,
                            sizeBytes = size,
                            mimeType = item.mimeType ?: doc.type,
                            downloadId = item.id,
                            category = item.category
                        )
                    }
                }
            }
        }

        val privateFile = stagingManager.findExistingPrivateFile(item.fileName, item.category)
        if (privateFile != null && privateFile.exists() && privateFile.isFile) {
            return@withContext ArchiveSource(
                uriString = Uri.fromFile(privateFile).toString(),
                displayName = item.fileName,
                sizeBytes = privateFile.length(),
                mimeType = item.mimeType,
                downloadId = item.id,
                category = item.category
            )
        }

        val staged = stagingManager.stagingFile(item.id)
        if (staged.exists() && staged.isFile) {
            return@withContext ArchiveSource(
                uriString = Uri.fromFile(staged).toString(),
                displayName = item.fileName,
                sizeBytes = staged.length(),
                mimeType = item.mimeType,
                downloadId = item.id,
                category = item.category
            )
        }

        null
    }

    suspend fun inspect(source: ArchiveSource): AppResult<ArchiveInspection> = withContext(dispatchers.io) {
        cleanupStaleTempFiles()
        try {
            val header = readMagicHeader(source.uriString)
                ?: return@withContext AppResult.Failure(
                    AppError(ErrorClass.STORAGE, "archive_unreadable", "Archive file is missing or cannot be read.")
                )

            val format = ArchiveFormatDetector.detect(
                fileName = source.displayName,
                headerBytes = header,
                mimeType = source.mimeType
            )

            when (format) {
                ArchiveFormat.RAR_UNSUPPORTED -> return@withContext AppResult.Failure(
                    AppError(ErrorClass.VALIDATION, "archive_rar_unsupported", "RAR archives are not supported yet.")
                )
                ArchiveFormat.UNKNOWN -> return@withContext AppResult.Failure(
                    AppError(ErrorClass.VALIDATION, "archive_unsupported", "Unsupported or corrupted archive format.")
                )
                else -> Unit
            }

            val rawEntries = when (format) {
                ArchiveFormat.ZIP -> inspectZip(source)
                ArchiveFormat.SEVEN_Z -> inspectSevenZ(source)
                ArchiveFormat.TAR -> inspectTar(source, ArchiveFormat.TAR)
                ArchiveFormat.TAR_GZ -> inspectTar(source, ArchiveFormat.TAR_GZ)
                ArchiveFormat.TAR_XZ -> inspectTar(source, ArchiveFormat.TAR_XZ)
                ArchiveFormat.GZIP -> inspectSingleCompressed(source, ArchiveFormat.GZIP)
                ArchiveFormat.XZ -> inspectSingleCompressed(source, ArchiveFormat.XZ)
                else -> emptyList()
            }

            AppResult.Success(buildInspection(source, format, rawEntries))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: PasswordRequiredException) {
            AppResult.Failure(
                AppError(ErrorClass.AUTH, "archive_password_required", "This archive is password-protected.")
            )
        } catch (e: UnsupportedZipFeatureException) {
            val code = if (e.feature == UnsupportedZipFeatureException.Feature.ENCRYPTION) {
                "archive_password_required"
            } else {
                "archive_unsupported_feature"
            }
            AppResult.Failure(
                AppError(ErrorClass.AUTH, code, "This archive uses encryption or an unsupported compression feature.")
            )
        } catch (e: SecurityException) {
            RedactingLogger.w(TAG, "Security rejection while inspecting archive: ${e.message}")
            AppResult.Failure(
                AppError(ErrorClass.VALIDATION, "archive_unsafe", "Archive contains unsafe paths.")
            )
        } catch (e: Exception) {
            RedactingLogger.e(TAG, "Inspect failed: ${e.javaClass.simpleName}: ${e.message}")
            AppResult.Failure(
                AppError(ErrorClass.PERMANENT, "archive_corrupt", "Could not read archive contents.")
            )
        }
    }

    suspend fun extract(
        source: ArchiveSource,
        selectedPaths: Set<String>?,
        destination: ExtractDestination,
        duplicatePolicy: DuplicatePolicy,
        expectedTotalBytes: Long = 0L,
        expectedFileCount: Int = 0,
        onProgress: (ExtractProgress) -> Unit = {}
    ): AppResult<ExtractResult> = withContext(dispatchers.io) {
        cleanupStaleTempFiles()
        onProgress(
            ExtractProgress(
                phase = ExtractPhase.PREPARING,
                totalFiles = expectedFileCount,
                totalBytes = expectedTotalBytes
            )
        )

        var sink: ExtractionSink? = null
        try {
            val header = readMagicHeader(source.uriString)
                ?: return@withContext AppResult.Failure(
                    AppError(ErrorClass.STORAGE, "archive_unreadable", "Archive file is missing or cannot be read.")
                )

            val format = ArchiveFormatDetector.detect(
                fileName = source.displayName,
                headerBytes = header,
                mimeType = source.mimeType
            )
            if (!format.isSupported) {
                val code = if (format == ArchiveFormat.RAR_UNSUPPORTED) "archive_rar_unsupported" else "archive_unsupported"
                return@withContext AppResult.Failure(
                    AppError(ErrorClass.VALIDATION, code, "Unsupported archive format.")
                )
            }

            val sinkResult = openDestinationSink(source, destination, expectedTotalBytes)
            if (sinkResult is AppResult.Failure) {
                onProgress(ExtractProgress(phase = ExtractPhase.FAILED, error = sinkResult.error))
                return@withContext sinkResult
            }
            sink = (sinkResult as AppResult.Success).value

            val tracker = ProgressTracker(
                totalFiles = expectedFileCount,
                totalBytes = expectedTotalBytes,
                destinationLabel = sink.label,
                onProgress = onProgress
            )
            tracker.emit(force = true)

            when (format) {
                ArchiveFormat.ZIP -> extractZip(source, selectedPaths, duplicatePolicy, sink, tracker)
                ArchiveFormat.SEVEN_Z -> extractSevenZ(source, selectedPaths, duplicatePolicy, sink, tracker)
                ArchiveFormat.TAR -> extractTar(source, ArchiveFormat.TAR, selectedPaths, duplicatePolicy, sink, tracker)
                ArchiveFormat.TAR_GZ -> extractTar(source, ArchiveFormat.TAR_GZ, selectedPaths, duplicatePolicy, sink, tracker)
                ArchiveFormat.TAR_XZ -> extractTar(source, ArchiveFormat.TAR_XZ, selectedPaths, duplicatePolicy, sink, tracker)
                ArchiveFormat.GZIP -> extractSingleCompressed(source, ArchiveFormat.GZIP, selectedPaths, duplicatePolicy, sink, tracker)
                ArchiveFormat.XZ -> extractSingleCompressed(source, ArchiveFormat.XZ, selectedPaths, duplicatePolicy, sink, tracker)
                else -> Unit
            }

            val finalProgress = ExtractProgress(
                phase = ExtractPhase.COMPLETED,
                processedFiles = tracker.extractedFiles,
                totalFiles = maxOf(expectedFileCount, tracker.extractedFiles),
                extractedBytes = tracker.extractedBytes,
                totalBytes = maxOf(expectedTotalBytes, tracker.extractedBytes),
                skippedFiles = tracker.skippedFiles,
                destinationLabel = sink.label
            )
            onProgress(finalProgress)

            AppResult.Success(
                ExtractResult(
                    extractedFiles = tracker.extractedFiles,
                    skippedFiles = tracker.skippedFiles,
                    extractedBytes = tracker.extractedBytes,
                    destinationLabel = sink.label,
                    destinationUriOrPath = sink.uriOrPath
                )
            )
        } catch (ce: CancellationException) {
            onProgress(
                ExtractProgress(
                    phase = ExtractPhase.CANCELLED,
                    destinationLabel = sink?.label.orEmpty()
                )
            )
            throw ce
        } catch (e: InsufficientSpaceException) {
            val err = AppError(ErrorClass.STORAGE, "insufficient_space", "Not enough free storage space to extract.")
            onProgress(ExtractProgress(phase = ExtractPhase.FAILED, error = err))
            AppResult.Failure(err)
        } catch (e: PasswordRequiredException) {
            val err = AppError(ErrorClass.AUTH, "archive_password_required", "Password-protected archives cannot be extracted.")
            onProgress(ExtractProgress(phase = ExtractPhase.FAILED, error = err))
            AppResult.Failure(err)
        } catch (e: UnsupportedZipFeatureException) {
            val code = if (e.feature == UnsupportedZipFeatureException.Feature.ENCRYPTION) {
                "archive_password_required"
            } else {
                "archive_unsupported_feature"
            }
            val err = AppError(ErrorClass.AUTH, code, "Archive uses encryption or an unsupported compression method.")
            onProgress(ExtractProgress(phase = ExtractPhase.FAILED, error = err))
            AppResult.Failure(err)
        } catch (e: Exception) {
            RedactingLogger.e(TAG, "Extract failed: ${e.javaClass.simpleName}: ${e.message}")
            val err = AppError(ErrorClass.STORAGE, "archive_extract_failed", "Failed to extract archive.")
            onProgress(ExtractProgress(phase = ExtractPhase.FAILED, error = err))
            AppResult.Failure(err)
        }
    }

    // -------------------------------------------------------------------------
    // Format-specific inspection
    // -------------------------------------------------------------------------

    private suspend fun inspectZip(source: ArchiveSource): List<ArchiveEntry> {
        val entries = ArrayList<ArchiveEntry>(64)
        openInputStream(source.uriString)?.use { raw ->
            ZipArchiveInputStream(BufferedInputStream(raw, COPY_BUFFER_BYTES), "UTF-8", true, true).use { zis ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = zis.nextEntry ?: break
                    if (entries.size >= MAX_ARCHIVE_ENTRIES) break
                    val safe = sanitizeEntryPath(entry.name) ?: continue
                    val isEncrypted = entry.generalPurposeBit?.usesEncryption() == true
                    entries.add(
                        ArchiveEntry(
                            rawPath = entry.name,
                            normalizedPath = safe.normalizedPath,
                            name = safe.leafName,
                            parentPath = safe.parentPath,
                            isDirectory = entry.isDirectory,
                            uncompressedSize = entry.size,
                            compressedSize = entry.compressedSize,
                            lastModifiedMs = entry.time.takeIf { it > 0L },
                            isEncrypted = isEncrypted
                        )
                    )
                }
            }
        } ?: throw IllegalStateException("Cannot open ZIP input stream")
        return entries
    }

    private suspend fun inspectSevenZ(source: ArchiveSource): List<ArchiveEntry> {
        val entries = ArrayList<ArchiveEntry>(64)
        withLocalSeekableFile(source) { localFile ->
            SevenZFile.builder().setFile(localFile).get().use { sevenZ ->
                for (entry in sevenZ.entries) {
                    currentCoroutineContext().ensureActive()
                    if (entries.size >= MAX_ARCHIVE_ENTRIES) break
                    val rawName = entry.name ?: continue
                    val safe = sanitizeEntryPath(rawName) ?: continue
                    val isEncrypted = entry.contentMethods?.any {
                        it.method == SevenZMethod.AES256SHA256
                    } == true
                    entries.add(
                        ArchiveEntry(
                            rawPath = rawName,
                            normalizedPath = safe.normalizedPath,
                            name = safe.leafName,
                            parentPath = safe.parentPath,
                            isDirectory = entry.isDirectory,
                            uncompressedSize = entry.size,
                            compressedSize = -1L,
                            lastModifiedMs = if (entry.hasLastModifiedDate) entry.lastModifiedDate?.time else null,
                            isEncrypted = isEncrypted
                        )
                    )
                }
            }
        }
        return entries
    }

    private suspend fun inspectTar(source: ArchiveSource, format: ArchiveFormat): List<ArchiveEntry> {
        val entries = ArrayList<ArchiveEntry>(64)
        openTarInputStream(source.uriString, format).use { tis ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry: TarArchiveEntry = tis.nextEntry ?: break
                if (entries.size >= MAX_ARCHIVE_ENTRIES) break
                // Block symlinks, hardlinks, FIFOs and device nodes for safety.
                if (entry.isSymbolicLink || entry.isLink || (!entry.isFile && !entry.isDirectory)) {
                    continue
                }
                val safe = sanitizeEntryPath(entry.name) ?: continue
                entries.add(
                    ArchiveEntry(
                        rawPath = entry.name,
                        normalizedPath = safe.normalizedPath,
                        name = safe.leafName,
                        parentPath = safe.parentPath,
                        isDirectory = entry.isDirectory,
                        uncompressedSize = entry.size,
                        compressedSize = -1L,
                        lastModifiedMs = entry.lastModifiedDate?.time,
                        isEncrypted = false
                    )
                )
            }
        }
        return entries
    }

    private suspend fun inspectSingleCompressed(source: ArchiveSource, format: ArchiveFormat): List<ArchiveEntry> {
        currentCoroutineContext().ensureActive()
        val headerName = if (format == ArchiveFormat.GZIP) {
            runCatching {
                openInputStream(source.uriString)?.use { raw ->
                    GzipCompressorInputStream(BufferedInputStream(raw, 8192), true).use { gz ->
                        gz.metaData?.fileName
                    }
                }
            }.getOrNull()
        } else {
            null
        }
        val innerName = ArchiveFormatDetector.singleCompressedInnerName(source.displayName, format, headerName)
        return listOf(
            ArchiveEntry(
                rawPath = innerName,
                normalizedPath = innerName,
                name = innerName,
                parentPath = "",
                isDirectory = false,
                uncompressedSize = -1L,
                compressedSize = source.sizeBytes ?: -1L,
                lastModifiedMs = null,
                isEncrypted = false
            )
        )
    }

    private fun buildInspection(
        source: ArchiveSource,
        format: ArchiveFormat,
        rawEntries: List<ArchiveEntry>
    ): ArchiveInspection {
        val byPath = LinkedHashMap<String, ArchiveEntry>(rawEntries.size)

        for (entry in rawEntries) {
            // Synthesize missing ancestor directory entries so folder navigation always works.
            var parent = entry.parentPath
            while (parent.isNotEmpty() && parent !in byPath) {
                val grandParent = parent.substringBeforeLast('/', "")
                val dirName = parent.substringAfterLast('/')
                byPath[parent] = ArchiveEntry(
                    rawPath = "$parent/",
                    normalizedPath = parent,
                    name = dirName,
                    parentPath = grandParent,
                    isDirectory = true,
                    uncompressedSize = 0L,
                    compressedSize = 0L
                )
                parent = grandParent
            }
            val existing = byPath[entry.normalizedPath]
            if (existing == null || (!entry.isDirectory && existing.isDirectory)) {
                byPath[entry.normalizedPath] = entry
            }
        }

        val sorted = byPath.values.sortedWith(
            compareBy<ArchiveEntry>({ it.parentPath }, { !it.isDirectory }, { it.name.lowercase() })
        )

        var fileCount = 0
        var dirCount = 0
        var totalUncompressed = 0L
        var totalCompressed = 0L
        var hasEncrypted = false
        var hasUnknown = false

        for (e in sorted) {
            if (e.isEncrypted) hasEncrypted = true
            if (e.isDirectory) {
                dirCount++
            } else {
                fileCount++
                if (e.uncompressedSize >= 0L) {
                    totalUncompressed += e.uncompressedSize
                } else {
                    hasUnknown = true
                }
                if (e.compressedSize >= 0L) {
                    totalCompressed += e.compressedSize
                }
            }
        }

        val effectiveCompressed = if (totalCompressed > 0L) {
            totalCompressed
        } else {
            source.sizeBytes ?: 0L
        }

        return ArchiveInspection(
            source = source,
            format = format,
            entries = sorted,
            fileCount = fileCount,
            directoryCount = dirCount,
            totalUncompressedBytes = totalUncompressed,
            totalCompressedBytes = effectiveCompressed,
            hasEncryptedEntries = hasEncrypted,
            hasUnknownSizes = hasUnknown
        )
    }

    // -------------------------------------------------------------------------
    // Format-specific extraction
    // -------------------------------------------------------------------------

    private suspend fun extractZip(
        source: ArchiveSource,
        selectedPaths: Set<String>?,
        policy: DuplicatePolicy,
        sink: ExtractionSink,
        tracker: ProgressTracker
    ) {
        openInputStream(source.uriString)?.use { raw ->
            ZipArchiveInputStream(BufferedInputStream(raw, COPY_BUFFER_BYTES), "UTF-8", true, true).use { zis ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = zis.nextEntry ?: break
                    val safe = sanitizeEntryPath(entry.name) ?: continue
                    if (!shouldExtract(safe.normalizedPath, entry.isDirectory, selectedPaths)) continue

                    if (entry.isDirectory) {
                        sink.ensureDirectory(safe.segments)
                        continue
                    }

                    if (entry.generalPurposeBit?.usesEncryption() == true) {
                        throw PasswordRequiredException(entry.name)
                    }

                    tracker.currentEntryName = safe.leafName
                    tracker.emit(force = true)

                    val handle = sink.openFileForWrite(safe.parentSegments, safe.leafName, policy)
                    if (handle == null) {
                        tracker.skippedFiles++
                        tracker.emit(force = true)
                        continue
                    }

                    writeEntrySafely(handle, sink, tracker) { out ->
                        copyStreamWithGuard(zis, out, buffer, sink, tracker)
                    }
                }
            }
        } ?: throw IllegalStateException("Cannot open ZIP input stream")
    }

    private suspend fun extractSevenZ(
        source: ArchiveSource,
        selectedPaths: Set<String>?,
        policy: DuplicatePolicy,
        sink: ExtractionSink,
        tracker: ProgressTracker
    ) {
        withLocalSeekableFile(source) { localFile ->
            SevenZFile.builder().setFile(localFile).get().use { sevenZ ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = sevenZ.nextEntry ?: break
                    val rawName = entry.name ?: continue
                    val safe = sanitizeEntryPath(rawName) ?: continue
                    if (!shouldExtract(safe.normalizedPath, entry.isDirectory, selectedPaths)) continue

                    if (entry.isDirectory) {
                        sink.ensureDirectory(safe.segments)
                        continue
                    }

                    tracker.currentEntryName = safe.leafName
                    tracker.emit(force = true)

                    val handle = sink.openFileForWrite(safe.parentSegments, safe.leafName, policy)
                    if (handle == null) {
                        tracker.skippedFiles++
                        tracker.emit(force = true)
                        continue
                    }

                    writeEntrySafely(handle, sink, tracker) { out ->
                        if (entry.hasStream()) {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = sevenZ.read(buffer)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                                tracker.onBytesWritten(read.toLong(), sink)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun extractTar(
        source: ArchiveSource,
        format: ArchiveFormat,
        selectedPaths: Set<String>?,
        policy: DuplicatePolicy,
        sink: ExtractionSink,
        tracker: ProgressTracker
    ) {
        openTarInputStream(source.uriString, format).use { tis ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = tis.nextEntry ?: break
                if (entry.isSymbolicLink || entry.isLink || (!entry.isFile && !entry.isDirectory)) {
                    continue
                }
                val safe = sanitizeEntryPath(entry.name) ?: continue
                if (!shouldExtract(safe.normalizedPath, entry.isDirectory, selectedPaths)) continue

                if (entry.isDirectory) {
                    sink.ensureDirectory(safe.segments)
                    continue
                }

                tracker.currentEntryName = safe.leafName
                tracker.emit(force = true)

                val handle = sink.openFileForWrite(safe.parentSegments, safe.leafName, policy)
                if (handle == null) {
                    tracker.skippedFiles++
                    tracker.emit(force = true)
                    continue
                }

                writeEntrySafely(handle, sink, tracker) { out ->
                    copyStreamWithGuard(tis, out, buffer, sink, tracker)
                }
            }
        }
    }

    private suspend fun extractSingleCompressed(
        source: ArchiveSource,
        format: ArchiveFormat,
        selectedPaths: Set<String>?,
        policy: DuplicatePolicy,
        sink: ExtractionSink,
        tracker: ProgressTracker
    ) {
        openInputStream(source.uriString)?.use { raw ->
            val buffered = BufferedInputStream(raw, COPY_BUFFER_BYTES)
            val decompressed: InputStream = when (format) {
                ArchiveFormat.GZIP -> GzipCompressorInputStream(buffered, true)
                ArchiveFormat.XZ -> XZCompressorInputStream(buffered)
                else -> throw IllegalArgumentException("Unexpected format: $format")
            }
            decompressed.use { input ->
                val headerName = (input as? GzipCompressorInputStream)?.metaData?.fileName
                val innerName = ArchiveFormatDetector.singleCompressedInnerName(
                    fileName = source.displayName,
                    format = format,
                    headerName = headerName
                )
                if (selectedPaths != null && innerName !in selectedPaths) return

                tracker.currentEntryName = innerName
                tracker.emit(force = true)

                val handle = sink.openFileForWrite(emptyList(), innerName, policy)
                if (handle == null) {
                    tracker.skippedFiles++
                    tracker.emit(force = true)
                    return
                }

                val buffer = ByteArray(COPY_BUFFER_BYTES)
                writeEntrySafely(handle, sink, tracker) { out ->
                    copyStreamWithGuard(input, out, buffer, sink, tracker)
                }
            }
        } ?: throw IllegalStateException("Cannot open compressed stream")
    }

    private suspend fun writeEntrySafely(
        handle: OutputHandle,
        sink: ExtractionSink,
        tracker: ProgressTracker,
        writer: suspend (OutputStream) -> Unit
    ) {
        var succeeded = false
        try {
            handle.outputStream.use { out ->
                writer(out)
                out.flush()
            }
            succeeded = true
            tracker.extractedFiles++
            tracker.emit(force = true)
        } finally {
            if (!succeeded) {
                runCatching { handle.deletePartial() }
            }
        }
    }

    private suspend fun copyStreamWithGuard(
        input: InputStream,
        output: OutputStream,
        buffer: ByteArray,
        sink: ExtractionSink,
        tracker: ProgressTracker
    ) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            if (read > 0) {
                output.write(buffer, 0, read)
                tracker.onBytesWritten(read.toLong(), sink)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Path sanitization (Zip-Slip / Path Traversal guard)
    // -------------------------------------------------------------------------

    internal data class SafeEntryPath(
        val segments: List<String>,
        val normalizedPath: String,
        val leafName: String,
        val parentPath: String,
        val parentSegments: List<String>
    )

    internal fun sanitizeEntryPath(rawPath: String): SafeEntryPath? {
        if (rawPath.isBlank() || rawPath.contains('\u0000')) return null
        val unified = rawPath.replace('\\', '/').trim()
        if (WINDOWS_DRIVE_PREFIX.matches(unified)) return null

        val rawSegments = unified.split('/')
        val cleanSegments = ArrayList<String>(rawSegments.size)

        for (seg in rawSegments) {
            val trimmed = seg.trim()
            if (trimmed.isEmpty() || trimmed == ".") continue
            if (trimmed == "..") {
                RedactingLogger.w(TAG, "Blocked Zip-Slip entry containing '..'")
                return null
            }
            val sanitized = FileNameSanitizer.sanitize(trimmed)
            if (sanitized.isBlank() || sanitized == "." || sanitized == "..") continue
            cleanSegments.add(sanitized)
            if (cleanSegments.size > MAX_PATH_DEPTH) {
                RedactingLogger.w(TAG, "Blocked overly nested archive entry (> $MAX_PATH_DEPTH levels)")
                return null
            }
        }

        if (cleanSegments.isEmpty()) return null
        val normalized = cleanSegments.joinToString("/")
        val leaf = cleanSegments.last()
        val parentSegs = if (cleanSegments.size > 1) cleanSegments.dropLast(1) else emptyList()
        val parent = parentSegs.joinToString("/")
        return SafeEntryPath(
            segments = cleanSegments,
            normalizedPath = normalized,
            leafName = leaf,
            parentPath = parent,
            parentSegments = parentSegs
        )
    }

    private fun shouldExtract(
        normalizedPath: String,
        isDirectory: Boolean,
        selectedPaths: Set<String>?
    ): Boolean {
        if (selectedPaths == null) return true
        if (normalizedPath in selectedPaths) return true

        // Check if any ancestor directory of this entry was selected.
        var slashIdx = normalizedPath.lastIndexOf('/')
        while (slashIdx > 0) {
            val ancestor = normalizedPath.substring(0, slashIdx)
            if (ancestor in selectedPaths) return true
            slashIdx = ancestor.lastIndexOf('/')
        }

        // If this is a directory, include it if any selected file lives inside it.
        if (isDirectory) {
            val prefix = "$normalizedPath/"
            if (selectedPaths.any { it.startsWith(prefix) }) return true
        }
        return false
    }

    // -------------------------------------------------------------------------
    // Stream & temporary seekable file helpers (SAF + Local File)
    // -------------------------------------------------------------------------

    private fun openInputStream(uriString: String): InputStream? {
        val uri = Uri.parse(uriString)
        return if (uri.scheme == "file") {
            val path = uri.path ?: return null
            FileInputStream(File(path))
        } else {
            context.contentResolver.openInputStream(uri)
        }
    }

    private fun openTarInputStream(uriString: String, format: ArchiveFormat): TarArchiveInputStream {
        val raw = openInputStream(uriString) ?: throw IllegalStateException("Cannot open TAR input stream")
        val buffered = BufferedInputStream(raw, COPY_BUFFER_BYTES)
        val wrapped: InputStream = when (format) {
            ArchiveFormat.TAR -> buffered
            ArchiveFormat.TAR_GZ -> GzipCompressorInputStream(buffered, true)
            ArchiveFormat.TAR_XZ -> XZCompressorInputStream(buffered)
            else -> throw IllegalArgumentException("Not a TAR format: $format")
        }
        return TarArchiveInputStream(wrapped, "UTF-8")
    }

    private fun readMagicHeader(uriString: String): ByteArray? = runCatching {
        openInputStream(uriString)?.use { input ->
            val buf = ByteArray(MAGIC_HEADER_BYTES)
            var offset = 0
            while (offset < buf.size) {
                val read = input.read(buf, offset, buf.size - offset)
                if (read == -1) break
                offset += read
            }
            if (offset == 0) ByteArray(0) else buf.copyOf(offset)
        }
    }.getOrNull()

    private fun tempCacheDirectory(): File =
        File(context.cacheDir, "archive_temp").apply { if (!exists()) mkdirs() }

    private fun cleanupStaleTempFiles() {
        val dir = tempCacheDirectory()
        val cutoff = System.currentTimeMillis() - 30L * 60L * 1000L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }

    /**
     * Provides a local seekable [File] for 7z archives.
     * - For `file://` URIs, uses the existing file directly (zero copy).
     * - For `content://` (SAF), copies to an isolated cache file and guarantees deletion on exit.
     */
    private suspend fun <T> withLocalSeekableFile(
        source: ArchiveSource,
        block: suspend (File) -> T
    ): T {
        val uri = Uri.parse(source.uriString)
        if (uri.scheme == "file") {
            val direct = uri.path?.let { File(it) }
                ?: throw IllegalStateException("Invalid local file path")
            return block(direct)
        }

        val tempDir = tempCacheDirectory()
        val expectedSize = source.sizeBytes ?: 0L
        if (expectedSize > 0L) {
            val freeCache = spaceChecker.availableBytes(tempDir)
            if (freeCache < expectedSize + StorageSpaceChecker.SAFETY_MARGIN_BYTES) {
                throw InsufficientSpaceException()
            }
        }

        val tempFile = File(tempDir, "tylos_7z_${System.nanoTime()}.tmp")
        try {
            openInputStream(source.uriString)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            } ?: throw IllegalStateException("Cannot read SAF stream for 7z")
            return block(tempFile)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    // -------------------------------------------------------------------------
    // Destination abstraction (SAF DocumentFile & App Private Storage)
    // -------------------------------------------------------------------------

    private fun openDestinationSink(
        source: ArchiveSource,
        destination: ExtractDestination,
        expectedTotalBytes: Long
    ): AppResult<ExtractionSink> {
        val subFolderName = if (destination.createArchiveSubfolder) {
            val raw = destination.customSubfolderName?.takeIf { it.isNotBlank() }
                ?: ArchiveFormatDetector.archiveStemName(source.displayName)
            FileNameSanitizer.sanitize(raw)
        } else {
            null
        }

        return when (destination) {
            is ExtractDestination.PrivateStorage -> {
                val base = stagingManager.privateCompletedDirectory()
                val free = spaceChecker.availableBytes(base)
                val required = expectedTotalBytes.coerceAtLeast(0L) + StorageSpaceChecker.SAFETY_MARGIN_BYTES
                if (expectedTotalBytes > 0L && free < required) {
                    return AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "insufficient_space", "Not enough free storage space.")
                    )
                }
                val rootDir = if (subFolderName != null) {
                    val candidate = resolveUniquePrivateSubdir(base, subFolderName)
                    if (!candidate.exists() && !candidate.mkdirs()) {
                        return AppResult.Failure(
                            AppError(ErrorClass.STORAGE, "dest_create_failed", "Could not create extraction folder.")
                        )
                    }
                    candidate
                } else {
                    base
                }
                AppResult.Success(FileSink(rootDir, spaceChecker))
            }

            is ExtractDestination.SafTree -> {
                val parsed = runCatching { Uri.parse(destination.treeUri) }.getOrNull()
                    ?: return AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "tree_unavailable", "Selected destination folder is invalid.")
                    )
                val tree = DocumentFile.fromTreeUri(context, parsed)
                    ?: return AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "tree_unavailable", "Selected destination folder is unavailable.")
                    )
                if (!tree.canWrite()) {
                    return AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "tree_readonly", "Selected destination folder is not writable.")
                    )
                }

                if (expectedTotalBytes > 0L) {
                    val destFree = spaceChecker.destinationFreeBytes(destination.treeUri)
                    if (destFree != null && destFree < expectedTotalBytes) {
                        return AppResult.Failure(
                            AppError(ErrorClass.STORAGE, "insufficient_space", "Not enough free space in destination folder.")
                        )
                    }
                }

                val targetRoot = if (subFolderName != null) {
                    val existing = tree.findFile(subFolderName)
                    when {
                        existing != null && existing.isDirectory && existing.canWrite() -> existing
                        existing == null -> tree.createDirectory(subFolderName)
                            ?: return AppResult.Failure(
                                AppError(ErrorClass.STORAGE, "dest_create_failed", "Could not create subfolder in destination.")
                            )
                        else -> {
                            var created: DocumentFile? = null
                            for (i in 1..99) {
                                val alt = "$subFolderName ($i)"
                                if (tree.findFile(alt) == null) {
                                    created = tree.createDirectory(alt)
                                    break
                                }
                            }
                            created ?: return AppResult.Failure(
                                AppError(ErrorClass.STORAGE, "dest_create_failed", "Could not create subfolder in destination.")
                            )
                        }
                    }
                } else {
                    tree
                }

                AppResult.Success(
                    SafSink(
                        context = context,
                        rootDir = targetRoot,
                        treeUriString = destination.treeUri,
                        spaceChecker = spaceChecker
                    )
                )
            }
        }
    }

    private fun resolveUniquePrivateSubdir(base: File, desiredName: String): File {
        val direct = File(base, desiredName)
        if (!direct.exists() || direct.isDirectory) return direct
        for (i in 1..99) {
            val alt = File(base, "$desiredName ($i)")
            if (!alt.exists() || alt.isDirectory) return alt
        }
        return File(base, "${desiredName}_${System.currentTimeMillis()}")
    }

    private interface OutputHandle {
        val outputStream: OutputStream
        fun deletePartial()
    }

    private interface ExtractionSink {
        val label: String
        val uriOrPath: String
        fun ensureDirectory(segments: List<String>)
        fun openFileForWrite(
            parentSegments: List<String>,
            fileName: String,
            policy: DuplicatePolicy
        ): OutputHandle?
        fun verifyRuntimeFreeSpace()
    }

    private class FileSink(
        private val rootDir: File,
        private val spaceChecker: StorageSpaceChecker
    ) : ExtractionSink {
        private val canonicalRoot: File = rootDir.canonicalFile
        private val canonicalPrefix: String = canonicalRoot.path.let {
            if (it.endsWith(File.separator)) it else "$it${File.separator}"
        }

        override val label: String = rootDir.name
        override val uriOrPath: String = Uri.fromFile(rootDir).toString()

        override fun ensureDirectory(segments: List<String>) {
            if (segments.isEmpty()) return
            val target = resolveConfined(segments)
            if (!target.exists()) {
                target.mkdirs()
            }
        }

        override fun openFileForWrite(
            parentSegments: List<String>,
            fileName: String,
            policy: DuplicatePolicy
        ): OutputHandle? {
            val parentDir = if (parentSegments.isEmpty()) canonicalRoot else resolveConfined(parentSegments)
            if (!parentDir.exists() && !parentDir.mkdirs()) {
                throw IllegalStateException("Could not create parent directory")
            }

            val safeName = FileNameSanitizer.sanitize(fileName)
            val resolvedFile = resolveDuplicate(parentDir, safeName, policy) ?: return null
            assertConfined(resolvedFile)

            val fos = FileOutputStream(resolvedFile)
            return object : OutputHandle {
                override val outputStream: OutputStream = fos
                override fun deletePartial() {
                    runCatching { fos.close() }
                    runCatching { resolvedFile.delete() }
                }
            }
        }

        override fun verifyRuntimeFreeSpace() {
            val free = spaceChecker.availableBytes(canonicalRoot)
            if (free < StorageSpaceChecker.SAFETY_MARGIN_BYTES) {
                throw InsufficientSpaceException()
            }
        }

        private fun resolveDuplicate(parentDir: File, fileName: String, policy: DuplicatePolicy): File? {
            val direct = File(parentDir, fileName)
            if (!direct.exists()) return direct
            return when (policy) {
                DuplicatePolicy.SKIP -> null
                DuplicatePolicy.OVERWRITE -> {
                    if (direct.isDirectory) {
                        var idx = 1
                        var alt = File(parentDir, FileNameSanitizer.withSuffix(fileName, idx))
                        while (alt.exists() && idx < 999) {
                            idx++
                            alt = File(parentDir, FileNameSanitizer.withSuffix(fileName, idx))
                        }
                        alt
                    } else {
                        direct
                    }
                }
                DuplicatePolicy.SUFFIX -> {
                    var idx = 1
                    var candidate = File(parentDir, FileNameSanitizer.withSuffix(fileName, idx))
                    while (candidate.exists() && idx < 999) {
                        idx++
                        candidate = File(parentDir, FileNameSanitizer.withSuffix(fileName, idx))
                    }
                    candidate
                }
            }
        }

        private fun resolveConfined(segments: List<String>): File {
            var current = canonicalRoot
            for (seg in segments) {
                current = File(current, seg)
            }
            assertConfined(current)
            return current
        }

        private fun assertConfined(file: File) {
            val canonical = file.canonicalFile
            if (canonical != canonicalRoot && !canonical.path.startsWith(canonicalPrefix)) {
                throw SecurityException("Zip-Slip path confinement violation")
            }
        }
    }

    private class SafSink(
        private val context: Context,
        private val rootDir: DocumentFile,
        private val treeUriString: String,
        private val spaceChecker: StorageSpaceChecker
    ) : ExtractionSink {
        private val dirCache = HashMap<String, DocumentFile>().apply {
            put("", rootDir)
        }
        private val childrenCache = HashMap<String, MutableMap<String, DocumentFile>>()

        override val label: String = rootDir.name ?: "SAF Folder"
        override val uriOrPath: String = rootDir.uri.toString()

        override fun ensureDirectory(segments: List<String>) {
            resolveDirectory(segments)
        }

        override fun openFileForWrite(
            parentSegments: List<String>,
            fileName: String,
            policy: DuplicatePolicy
        ): OutputHandle? {
            val parentKey = parentSegments.joinToString("/")
            val parentDoc = resolveDirectory(parentSegments)
            val children = getChildrenMap(parentKey, parentDoc)

            val safeName = FileNameSanitizer.sanitize(fileName)
            val existing = children[safeName]

            val finalName: String = when {
                existing == null -> safeName
                policy == DuplicatePolicy.SKIP -> return null
                policy == DuplicatePolicy.OVERWRITE -> {
                    if (!existing.isDirectory) {
                        runCatching { existing.delete() }
                        children.remove(safeName)
                        safeName
                    } else {
                        nextAvailableName(safeName, children)
                    }
                }
                else -> nextAvailableName(safeName, children)
            }

            // Use application/octet-stream when filename has an extension to prevent SAF double-extension bugs.
            val created = parentDoc.createFile("application/octet-stream", finalName)
                ?: throw IllegalStateException("SAF createFile failed for $finalName")
            children[finalName] = created

            val out = runCatching { context.contentResolver.openOutputStream(created.uri, "wt") }.getOrNull()
                ?: context.contentResolver.openOutputStream(created.uri, "w")
                ?: run {
                    runCatching { created.delete() }
                    children.remove(finalName)
                    throw IllegalStateException("SAF openOutputStream failed for $finalName")
                }

            return object : OutputHandle {
                override val outputStream: OutputStream = out
                override fun deletePartial() {
                    runCatching { out.close() }
                    runCatching { created.delete() }
                    children.remove(finalName)
                }
            }
        }

        override fun verifyRuntimeFreeSpace() {
            val free = spaceChecker.destinationFreeBytes(treeUriString)
            if (free != null && free < StorageSpaceChecker.SAFETY_MARGIN_BYTES) {
                throw InsufficientSpaceException()
            }
        }

        private fun resolveDirectory(segments: List<String>): DocumentFile {
            if (segments.isEmpty()) return rootDir
            val fullKey = segments.joinToString("/")
            dirCache[fullKey]?.let { return it }

            var currentDoc = rootDir
            var currentKey = ""
            for (seg in segments) {
                val safeSeg = FileNameSanitizer.sanitize(seg)
                val nextKey = if (currentKey.isEmpty()) safeSeg else "$currentKey/$safeSeg"
                val cached = dirCache[nextKey]
                if (cached != null) {
                    currentDoc = cached
                    currentKey = nextKey
                    continue
                }

                val children = getChildrenMap(currentKey, currentDoc)
                val existing = children[safeSeg]
                val nextDoc = when {
                    existing != null && existing.isDirectory -> existing
                    existing == null -> currentDoc.createDirectory(safeSeg)
                        ?: throw IllegalStateException("SAF createDirectory failed for $safeSeg")
                    else -> {
                        val altName = nextAvailableDirName(safeSeg, children)
                        currentDoc.createDirectory(altName)
                            ?: throw IllegalStateException("SAF createDirectory failed for $altName")
                    }
                }
                children[nextDoc.name ?: safeSeg] = nextDoc
                dirCache[nextKey] = nextDoc
                currentDoc = nextDoc
                currentKey = nextKey
            }
            return currentDoc
        }

        private fun getChildrenMap(dirKey: String, dirDoc: DocumentFile): MutableMap<String, DocumentFile> {
            return childrenCache.getOrPut(dirKey) {
                val map = HashMap<String, DocumentFile>()
                runCatching {
                    dirDoc.listFiles().forEach { child ->
                        val name = child.name
                        if (!name.isNullOrBlank()) {
                            map[name] = child
                        }
                    }
                }
                map
            }
        }

        private fun nextAvailableName(baseName: String, children: Map<String, DocumentFile>): String {
            var idx = 1
            var candidate = FileNameSanitizer.withSuffix(baseName, idx)
            while (candidate in children && idx < 999) {
                idx++
                candidate = FileNameSanitizer.withSuffix(baseName, idx)
            }
            return candidate
        }

        private fun nextAvailableDirName(baseName: String, children: Map<String, DocumentFile>): String {
            var idx = 1
            var candidate = "${baseName}_dir"
            while (candidate in children && idx < 999) {
                idx++
                candidate = "${baseName}_dir_$idx"
            }
            return candidate
        }
    }

    private class ProgressTracker(
        private val totalFiles: Int,
        private val totalBytes: Long,
        private val destinationLabel: String,
        private val onProgress: (ExtractProgress) -> Unit
    ) {
        var extractedFiles: Int = 0
        var skippedFiles: Int = 0
        var extractedBytes: Long = 0L
        var currentEntryName: String = ""

        private var lastEmitMs: Long = 0L
        private var bytesSinceSpaceCheck: Long = 0L

        fun onBytesWritten(delta: Long, sink: ExtractionSink) {
            extractedBytes += delta
            bytesSinceSpaceCheck += delta
            if (bytesSinceSpaceCheck >= RUNTIME_SPACE_CHECK_STEP_BYTES) {
                bytesSinceSpaceCheck = 0L
                sink.verifyRuntimeFreeSpace()
            }
            emit(force = false)
        }

        fun emit(force: Boolean) {
            val now = System.currentTimeMillis()
            if (!force && now - lastEmitMs < PROGRESS_EMIT_INTERVAL_MS) return
            lastEmitMs = now
            onProgress(
                ExtractProgress(
                    phase = ExtractPhase.EXTRACTING,
                    processedFiles = extractedFiles,
                    totalFiles = maxOf(totalFiles, extractedFiles),
                    extractedBytes = extractedBytes,
                    totalBytes = totalBytes,
                    currentEntryName = currentEntryName,
                    skippedFiles = skippedFiles,
                    destinationLabel = destinationLabel
                )
            )
        }
    }

    private class InsufficientSpaceException : Exception()
}
