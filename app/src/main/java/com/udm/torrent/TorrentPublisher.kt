package com.udm.torrent

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.udm.common.AppError
import com.udm.common.AppResult
import com.udm.common.DuplicatePolicy
import com.udm.common.ErrorClass
import com.udm.common.FileCategory
import com.udm.common.RedactingLogger
import com.udm.storage.CategoryFolderRouter
import com.udm.storage.FileNameSanitizer
import com.udm.storage.Publisher
import com.udm.storage.StagingManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TorrentPublisher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val publisher: Publisher,
    private val staging: StagingManager
) {
    companion object {
        private const val TAG = "TorrentPublisher"
    }

    data class StagedEntry(
        val file: File,
        val relativePath: String
    )

    data class PublishResult(
        val primaryUri: String,
        val publishedFileCount: Int
    )

    suspend fun publish(
        downloadId: Long,
        torrentName: String,
        category: FileCategory,
        treeUri: String?,
        duplicatePolicy: DuplicatePolicy,
        folderRoutingEnabled: Boolean,
        selectedFiles: List<TorrentFileSelection>
    ): AppResult<PublishResult> {
        val filesDir = staging.torrentFilesDir(downloadId)
        val entries = collectStagedEntries(filesDir, selectedFiles)
        if (entries.isEmpty()) {
            return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "torrent_empty_output", "No downloaded torrent files were found on disk.")
            )
        }

        if (entries.size == 1) {
            return publishSingleFile(
                entry = entries.first(),
                category = category,
                treeUri = treeUri,
                duplicatePolicy = duplicatePolicy,
                folderRoutingEnabled = folderRoutingEnabled
            )
        }

        return if (!treeUri.isNullOrBlank()) {
            publishMultiFileToSaf(
                entries = entries,
                torrentName = torrentName,
                category = category,
                treeUri = treeUri,
                duplicatePolicy = duplicatePolicy,
                folderRoutingEnabled = folderRoutingEnabled
            )
        } else {
            publishMultiFileToPrivate(
                entries = entries,
                torrentName = torrentName,
                category = category,
                duplicatePolicy = duplicatePolicy,
                folderRoutingEnabled = folderRoutingEnabled
            )
        }
    }

    private fun collectStagedEntries(
        filesDir: File,
        selectedFiles: List<TorrentFileSelection>
    ): List<StagedEntry> {
        val canonicalRoot = runCatching { filesDir.canonicalFile }.getOrDefault(filesDir)
        val wanted = selectedFiles.filter { it.selected }

        if (wanted.isNotEmpty()) {
            val matched = wanted.mapNotNull { item ->
                val candidate = File(filesDir, item.path)
                val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return@mapNotNull null
                if (!canonical.path.startsWith(canonicalRoot.path + File.separator)) return@mapNotNull null
                if (!canonical.exists() || !canonical.isFile) return@mapNotNull null
                StagedEntry(file = canonical, relativePath = item.path)
            }
            if (matched.isNotEmpty()) return matched
        }

        if (!filesDir.exists()) return emptyList()
        return filesDir.walkTopDown()
            .filter { it.isFile }
            .mapNotNull { file ->
                val rel = runCatching { file.relativeTo(filesDir).path }.getOrNull() ?: return@mapNotNull null
                StagedEntry(file = file, relativePath = rel)
            }
            .toList()
    }

    private suspend fun publishSingleFile(
        entry: StagedEntry,
        category: FileCategory,
        treeUri: String?,
        duplicatePolicy: DuplicatePolicy,
        folderRoutingEnabled: Boolean
    ): AppResult<PublishResult> {
        val safeName = FileNameSanitizer.sanitize(entry.file.name)
        val mime = guessMime(safeName)

        if (!treeUri.isNullOrBlank()) {
            val reserve = publisher.reserve(
                treeUri = treeUri,
                desiredName = safeName,
                mimeType = mime,
                policy = duplicatePolicy,
                category = category,
                folderRoutingEnabled = folderRoutingEnabled
            )
            if (reserve is AppResult.Failure) return reserve
            val plan = (reserve as AppResult.Success).value
            return when (val commit = publisher.commit(entry.file, plan, treeUri)) {
                is AppResult.Success -> AppResult.Success(PublishResult(commit.value, 1))
                is AppResult.Failure -> {
                    publisher.cleanupInterrupted(plan.targetUri)
                    commit
                }
            }
        }

        val targetDir = staging.privateCompletedDirectory(category, folderRoutingEnabled)
        val targetFile = resolvePrivateFile(targetDir, safeName, duplicatePolicy)
            ?: return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "name_skip", "A file with this name already exists.")
            )
        if (targetFile.exists() && duplicatePolicy == DuplicatePolicy.OVERWRITE) {
            targetFile.delete()
        }
        val moved = moveOrCopy(entry.file, targetFile)
        if (!moved) {
            return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "commit_failed", "Could not move torrent file to destination.")
            )
        }
        return AppResult.Success(PublishResult(targetFile.toURI().toString(), 1))
    }

    private fun publishMultiFileToSaf(
        entries: List<StagedEntry>,
        torrentName: String,
        category: FileCategory,
        treeUri: String,
        duplicatePolicy: DuplicatePolicy,
        folderRoutingEnabled: Boolean
    ): AppResult<PublishResult> {
        val rootTree = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            ?: return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "tree_unavailable", "The download folder is not available.")
            )
        if (!rootTree.canWrite()) {
            return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "tree_readonly", "The download folder cannot be written to.")
            )
        }

        val parentDir = if (folderRoutingEnabled) {
            val catName = CategoryFolderRouter.folderNameFor(category)
            rootTree.findFile(catName)?.takeIf { it.isDirectory && it.canWrite() }
                ?: runCatching { rootTree.createDirectory(catName) }.getOrNull()?.takeIf { it.canWrite() }
                ?: rootTree
        } else {
            rootTree
        }

        val folderBaseName = FileNameSanitizer.sanitize(torrentName)
        val torrentRootDir = createUniqueSafDirectory(parentDir, folderBaseName, duplicatePolicy)
            ?: return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "create_dir_failed", "Could not create torrent destination folder.")
            )

        var publishedCount = 0
        for (entry in entries) {
            val parts = sanitizeRelativeParts(entry.relativePath, folderBaseName)
            if (parts.isEmpty()) continue
            val fileName = parts.last()
            val subDirs = parts.dropLast(1)

            var currentDir = torrentRootDir
            for (segment in subDirs) {
                currentDir = currentDir.findFile(segment)?.takeIf { it.isDirectory }
                    ?: currentDir.createDirectory(segment)
                            ?: return AppResult.Failure(
                        AppError(ErrorClass.STORAGE, "create_subdir_failed", "Could not create subfolder in destination.")
                    )
            }

            val existing = currentDir.findFile(fileName)
            val resolvedFileName = when {
                existing == null -> fileName
                duplicatePolicy == DuplicatePolicy.OVERWRITE -> {
                    runCatching { existing.delete() }
                    fileName
                }
                duplicatePolicy == DuplicatePolicy.SKIP -> continue
                else -> findUniqueSafFileName(currentDir, fileName)
            }

            val created = currentDir.createFile("application/octet-stream", resolvedFileName)
                ?: return AppResult.Failure(
                    AppError(ErrorClass.STORAGE, "create_failed", "Could not create destination file: $resolvedFileName")
                )

            if (!writeFileToSaf(entry.file, created.uri)) {
                runCatching { created.delete() }
                return AppResult.Failure(
                    AppError(ErrorClass.STORAGE, "commit_failed", "Could not write torrent file to destination.")
                )
            }
            publishedCount++
        }

        return AppResult.Success(PublishResult(torrentRootDir.uri.toString(), publishedCount))
    }

    private fun publishMultiFileToPrivate(
        entries: List<StagedEntry>,
        torrentName: String,
        category: FileCategory,
        duplicatePolicy: DuplicatePolicy,
        folderRoutingEnabled: Boolean
    ): AppResult<PublishResult> {
        val parentDir = staging.privateCompletedDirectory(category, folderRoutingEnabled)
        val folderBaseName = FileNameSanitizer.sanitize(torrentName)
        val rootDir = resolveUniquePrivateDirectory(parentDir, folderBaseName, duplicatePolicy)
            ?: return AppResult.Failure(
                AppError(ErrorClass.STORAGE, "create_dir_failed", "Could not create private destination folder.")
            )
        val canonicalRoot = rootDir.canonicalFile

        var publishedCount = 0
        for (entry in entries) {
            val parts = sanitizeRelativeParts(entry.relativePath, folderBaseName)
            if (parts.isEmpty()) continue
            val relativeFile = parts.fold(canonicalRoot) { acc, part -> File(acc, part) }.canonicalFile
            if (!relativeFile.path.startsWith(canonicalRoot.path + File.separator)) continue

            relativeFile.parentFile?.mkdirs()
            val target = if (relativeFile.exists()) {
                when (duplicatePolicy) {
                    DuplicatePolicy.OVERWRITE -> {
                        relativeFile.delete()
                        relativeFile
                    }
                    DuplicatePolicy.SKIP -> continue
                    DuplicatePolicy.SUFFIX -> resolvePrivateFile(
                        relativeFile.parentFile ?: canonicalRoot,
                        relativeFile.name,
                        DuplicatePolicy.SUFFIX
                    ) ?: continue
                }
            } else {
                relativeFile
            }

            if (!moveOrCopy(entry.file, target)) {
                return AppResult.Failure(
                    AppError(ErrorClass.STORAGE, "commit_failed", "Could not save torrent files to private storage.")
                )
            }
            publishedCount++
        }

        return AppResult.Success(PublishResult(canonicalRoot.toURI().toString(), publishedCount))
    }

    private fun sanitizeRelativeParts(relativePath: String, rootFolderName: String): List<String> {
        val rawParts = relativePath.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .map { FileNameSanitizer.sanitize(it) }
            .filter { it.isNotBlank() }

        if (rawParts.size > 1 && rawParts.first().equals(rootFolderName, ignoreCase = true)) {
            return rawParts.drop(1)
        }
        return rawParts
    }

    private fun createUniqueSafDirectory(
        parent: DocumentFile,
        baseName: String,
        policy: DuplicatePolicy
    ): DocumentFile? {
        val existing = parent.findFile(baseName)
        if (existing == null) return parent.createDirectory(baseName)
        if (policy == DuplicatePolicy.OVERWRITE && existing.isDirectory && existing.canWrite()) {
            return existing
        }
        var idx = 1
        while (idx < 999) {
            val candidate = "$baseName ($idx)"
            if (parent.findFile(candidate) == null) {
                return parent.createDirectory(candidate)
            }
            idx++
        }
        return parent.createDirectory("$baseName (${System.currentTimeMillis()})")
    }

    private fun findUniqueSafFileName(dir: DocumentFile, fileName: String): String {
        var idx = 1
        while (idx < 999) {
            val candidate = FileNameSanitizer.withSuffix(fileName, idx)
            if (dir.findFile(candidate) == null) return candidate
            idx++
        }
        return FileNameSanitizer.withSuffix(fileName, 999)
    }

    private fun resolveUniquePrivateDirectory(
        parent: File,
        baseName: String,
        policy: DuplicatePolicy
    ): File? {
        val initial = File(parent, baseName)
        if (!initial.exists()) {
            return if (initial.mkdirs() || initial.isDirectory) initial else null
        }
        if (policy == DuplicatePolicy.OVERWRITE && initial.isDirectory) {
            return initial
        }
        var idx = 1
        while (idx < 999) {
            val candidate = File(parent, "$baseName ($idx)")
            if (!candidate.exists()) {
                return if (candidate.mkdirs() || candidate.isDirectory) candidate else null
            }
            idx++
        }
        return null
    }

    private fun resolvePrivateFile(dir: File, safeName: String, policy: DuplicatePolicy): File? {
        val baseDir = dir.canonicalFile
        val initial = File(baseDir, safeName).canonicalFile
        if (initial.parentFile != baseDir) return null
        if (!initial.exists()) return initial
        return when (policy) {
            DuplicatePolicy.OVERWRITE -> initial
            DuplicatePolicy.SKIP -> null
            DuplicatePolicy.SUFFIX -> {
                var idx = 1
                while (idx < 999) {
                    val candidate = File(baseDir, FileNameSanitizer.withSuffix(safeName, idx)).canonicalFile
                    if (candidate.parentFile == baseDir && !candidate.exists()) return candidate
                    idx++
                }
                File(baseDir, FileNameSanitizer.withSuffix(safeName, 999)).canonicalFile
            }
        }
    }

    private fun moveOrCopy(src: File, dst: File): Boolean {
        if (src.renameTo(dst)) return true
        return runCatching {
            src.copyTo(dst, overwrite = true)
            src.delete()
            true
        }.onFailure {
            RedactingLogger.w(TAG, "moveOrCopy failed: ${it.javaClass.simpleName}")
            runCatching { dst.delete() }
        }.getOrDefault(false)
    }
    private fun writeFileToSaf(source: File, destinationUri: Uri): Boolean = runCatching {
        val out = runCatching { context.contentResolver.openOutputStream(destinationUri, "wt") }.getOrNull()
            ?: context.contentResolver.openOutputStream(destinationUri, "w")
            ?: return false
        out.use { stream ->
            FileInputStream(source).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    stream.write(buffer, 0, read)
                }
                stream.flush()
            }
        }
        true
    }.onFailure {
    RedactingLogger.w(TAG, "writeFileToSaf failed: ${it.javaClass.simpleName}")
    }.getOrDefault(false)

    private fun guessMime(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
