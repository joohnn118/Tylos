package com.udm.data

import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.udm.common.RedactingLogger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocaleMirror @Inject constructor(
    private val settings: SettingsDataStore
) {
    fun currentTag(): String =
        AppCompatDelegate.getApplicationLocales()
            .toLanguageTags()
            .takeIf { it.isNotEmpty() }
            ?.substringBefore(',')
            ?: ""

    suspend fun refresh() {
        settings.mirrorLocaleTag(currentTag())
    }
}

@Singleton
class LocaleController @Inject constructor() {

    enum class Language(val tag: String) {
        SYSTEM(""),
        ENGLISH("en"),
        PERSIAN("fa");

        companion object {
            fun fromTag(tag: String): Language = when (tag.substringBefore('-').lowercase()) {
                "en" -> ENGLISH
                "fa" -> PERSIAN
                else -> SYSTEM
            }
        }
    }

    fun current(): Language = Language.fromTag(
        AppCompatDelegate.getApplicationLocales().toLanguageTags().substringBefore(',')
    )

    fun setLanguage(language: Language) {
        val locales = if (language == Language.SYSTEM) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(language.tag)
        }
        RedactingLogger.d(TAG, "Applying per-app locale: ${language.name}")
        AppCompatDelegate.setApplicationLocales(locales)
    }

    private companion object {
        const val TAG = "LocaleController"
    }
}
