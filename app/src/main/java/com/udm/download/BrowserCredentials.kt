package com.udm.download

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.udm.common.RedactingLogger
import com.udm.data.RequestContextDao
import com.udm.data.RequestContextEntity
import com.udm.data.TransientSecretStore
import com.udm.network.OriginScope
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TransientCredentialStore @Inject constructor(
    private val requestContextDao: RequestContextDao,
    private val legacySecretStore: TransientSecretStore
) {
    private val memoryOnly = ConcurrentHashMap<Long, Credentials>()
    private val keyLock = Any()

    data class Credentials(
        val userAgent: String?,
        val referer: String?,
        val cookieHeader: String?,
        val origin: String?
    )

    suspend fun store(
        downloadId: Long,
        url: String,
        userAgent: String?,
        referer: String?,
        cookieHeader: String?
    ) {
        val origin = OriginScope.registrableDomain(url)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || cookieHeader.isNullOrBlank()) {
            memoryOnly[downloadId] = Credentials(userAgent, referer, cookieHeader, origin)
            requestContextDao.upsert(
                RequestContextEntity(
                    downloadId = downloadId,
                    userAgent = userAgent,
                    referer = referer,
                    originHost = origin,
                    credentialOrigin = origin
                )
            )
            return
        }

        val sealed = runCatching { encrypt(cookieHeader.toByteArray(Charsets.UTF_8)) }
            .onFailure { RedactingLogger.w(TAG, "Encrypt failed: ${it.javaClass.simpleName}") }
            .getOrNull()

        if (sealed == null) {
            memoryOnly[downloadId] = Credentials(userAgent, referer, cookieHeader, origin)
            requestContextDao.upsert(
                RequestContextEntity(
                    downloadId = downloadId,
                    userAgent = userAgent,
                    referer = referer,
                    originHost = origin,
                    credentialOrigin = origin
                )
            )
            return
        }

        memoryOnly.remove(downloadId)
        requestContextDao.upsert(
            RequestContextEntity(
                downloadId = downloadId,
                userAgent = userAgent,
                referer = referer,
                originHost = origin,
                credentialOrigin = origin,
                encryptedCookieBlob = sealed.first,
                cookieIv = sealed.second
            )
        )
    }

    suspend fun load(downloadId: Long): Credentials? {
        memoryOnly[downloadId]?.let { return it }
        val row = requestContextDao.get(downloadId) ?: return null
        val cookie = row.encryptedCookieBlob?.let { blob ->
            val iv = row.cookieIv
            if (iv != null) {
                runCatching { String(decrypt(blob, iv), Charsets.UTF_8) }
                    .onFailure { RedactingLogger.w(TAG, "Decrypt failed: ${it.javaClass.simpleName}") }
                    .getOrNull()
            } else {
                legacySecretStore.unseal(blob)
            }
        }
        val effectiveOrigin = row.credentialOrigin ?: row.originHost?.let {
            OriginScope.registrableDomain("https://$it")
        }
        return Credentials(row.userAgent, row.referer, cookie, effectiveOrigin)
    }

    suspend fun purge(downloadId: Long) {
        memoryOnly.remove(downloadId)
        legacySecretStore.purge("cookie_$downloadId")
        requestContextDao.purge(downloadId)
    }

    private fun secretKey(): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        generator.generateKey()
    }

    private fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return cipher.doFinal(plain) to cipher.iv
    }

    private fun decrypt(cipherText: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(cipherText)
    }

    private companion object {
        const val TAG = "CredStore"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "udm_request_context_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
    }
}

@Singleton
class OriginScopedHeaderProvider @Inject constructor(
    private val credentialStore: TransientCredentialStore
) {
    suspend fun headersFor(downloadId: Long, requestUrl: String): Map<String, String> {
        val credentials = credentialStore.load(downloadId) ?: return emptyMap()
        val headers = LinkedHashMap<String, String>()

        credentials.userAgent?.takeIf { it.isNotBlank() }?.let { headers["User-Agent"] = it }

        val origin = credentials.origin
        val sameOrigin = origin != null && origin == OriginScope.registrableDomain(requestUrl)

        if (!sameOrigin) {
            if (!credentials.cookieHeader.isNullOrBlank()) {
                RedactingLogger.d(TAG, "Dropping credentials: cross-origin hop for id=$downloadId")
            }
            return headers
        }

        credentials.cookieHeader?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        credentials.referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
        return headers
    }

    private companion object {
        const val TAG = "OriginHeaders"
    }
}
