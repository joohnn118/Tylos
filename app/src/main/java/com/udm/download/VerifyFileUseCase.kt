package com.udm.download

import com.udm.common.AppDispatchers
import com.udm.common.DownloadStatus
import com.udm.common.FinalizationState
import com.udm.common.LatinText
import com.udm.data.DownloadDao
import com.udm.storage.Sha256Verifier
import com.udm.storage.StagingManager
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VerifyFileUseCase @Inject constructor(
    private val downloadDao: DownloadDao,
    private val stagingManager: StagingManager,
    private val verifier: Sha256Verifier,
    private val dispatchers: AppDispatchers
) {
    sealed interface Result {
        data class Match(val hexRaw: String, val hexDisplay: String) : Result
        data class Mismatch(
            val expected: String,
            val actual: String,
            val actualDisplay: String
        ) : Result
        data class Computed(val hexRaw: String, val hexDisplay: String) : Result
        data object FileMissing : Result
        data object NotCompleted : Result
    }

    suspend fun verify(downloadId: Long): Result = withContext(dispatchers.io) {
        val row = downloadDao.getById(downloadId) ?: return@withContext Result.NotCompleted
        if (row.status != DownloadStatus.COMPLETED) {
            return@withContext Result.NotCompleted
        }

        val actualHex: String? = when {
            !row.publishTargetUri.isNullOrBlank() && row.finalizationState == FinalizationState.PUBLISHED ->
                runCatching { verifier.hashUri(row.publishTargetUri) }.getOrNull()
            else -> {
                val privateFile = stagingManager.findExistingPrivateFile(row.fileName, row.category)
                    ?: stagingManager.stagingFile(row.id).takeIf { it.exists() }
                privateFile?.let { runCatching { verifier.hash(it) }.getOrNull() }
            }
        }

        if (actualHex.isNullOrBlank()) {
            return@withContext Result.FileMissing
        }

        val expected = row.expectedSha256?.trim()?.takeIf { it.isNotBlank() }
        val displayHex = LatinText.sha256(actualHex)

        return@withContext when {
            expected == null -> Result.Computed(actualHex, displayHex)
            actualHex.equals(expected, ignoreCase = true) -> Result.Match(actualHex, displayHex)
            else -> Result.Mismatch(expected, actualHex, displayHex)
        }
    }
}
