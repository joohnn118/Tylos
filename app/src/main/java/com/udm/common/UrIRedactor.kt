package com.udm.common

import android.net.Uri

object UrlRedactor {

    data class Result(
        val redacted: String,
        val hadCredentials: Boolean
    )

    fun strip(rawUrl: String): Result {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
            ?: return Result(rawUrl, false)

        val hadCredentials = !uri.userInfo.isNullOrEmpty() ||
                !uri.query.isNullOrEmpty() ||
                !uri.fragment.isNullOrEmpty()

        val cleanAuthority = buildString {
            val host = uri.host.orEmpty()
            append(host)
            if (uri.port != -1) {
                append(':').append(uri.port)
            }
        }.ifEmpty { null }

        val stripped = Uri.Builder()
            .scheme(uri.scheme)
            .encodedAuthority(cleanAuthority)
            .encodedPath(uri.encodedPath)
            .build()
            .toString()

        return Result(stripped, hadCredentials)
    }

    fun redact(rawUrl: String): String = strip(rawUrl).redacted
}
