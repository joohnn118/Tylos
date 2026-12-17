package com.udm

import com.udm.common.*
import com.udm.data.LocaleController
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class Phase9LocalizationTest {

    @Test
    fun bidiIsolationIsIdempotentAndStrippable() {
        val url = "https://example.com/archive_v1.zip"
        val isolated = BidiText.ltr(url)
        assertTrue(BidiText.isIsolated(isolated))
        assertEquals(isolated, BidiText.ltr(isolated))
        assertEquals(url, BidiText.strip(isolated))
    }

    @Test
    fun latinTextNormalizesPersianAndArabicDigitsForTechnicalCopy() {
        val dirty = "\u2066https://example.com/file_۱۲۳_٤٥٦.zip\u2069"
        val clean = LatinText.clean(dirty)
        assertEquals("https://example.com/file_123_456.zip", clean)
        assertTrue(LatinText.isCleanTechnical(clean))
        assertFalse(LatinText.isCleanTechnical(dirty))
    }

    @Test
    fun byteAndSpeedFormatRespectLocaleAndIsolateLtr() {
        val faLocale = Locale.forLanguageTag("fa-IR")
        val enLocale = Locale.US

        val enSize = ByteFormat.format(1_572_864L, enLocale) // 1.5 MB
        val faSize = ByteFormat.format(1_572_864L, faLocale)

        assertTrue(BidiText.isIsolated(enSize))
        assertTrue(BidiText.isIsolated(faSize))
        assertTrue(BidiText.strip(enSize).endsWith("MB"))
        assertTrue(BidiText.strip(faSize).endsWith("MB"))
        assertTrue(BidiText.strip(faSize).contains('۱'))

        val faSpeed = SpeedFormat.format(2_097_152L, faLocale)
        assertTrue(BidiText.isIsolated(faSpeed))
        assertTrue(BidiText.strip(faSpeed).endsWith("MB/s"))
    }

    @Test
    fun jalaliCalendarConvertsLeapAndStandardDatesAccurately() {
        // 2024-03-20 -> 1403/01/01 (Nowruz 1403)
        val nowruz1403 = JalaliDate.fromGregorian(2024, 3, 20)
        assertEquals(JalaliDate(1403, 1, 1), nowruz1403)
        assertEquals(GregorianDate(2024, 3, 20), nowruz1403.toGregorian())

        // 1403 is a Jalali leap year (Esfand has 30 days: 2025-03-20)
        val esfand30 = JalaliDate.fromGregorian(2025, 3, 20)
        assertEquals(JalaliDate(1403, 12, 30), esfand30)
        assertEquals(GregorianDate(2025, 3, 20), esfand30.toGregorian())

        // 2025-03-21 -> 1404/01/01
        val nowruz1404 = JalaliDate.fromGregorian(2025, 3, 21)
        assertEquals(JalaliDate(1404, 1, 1), nowruz1404)
    }

    @Test
    fun localeControllerMapsLanguageTagsPredictably() {
        assertEquals(LocaleController.Language.SYSTEM, LocaleController.Language.fromTag(""))
        assertEquals(LocaleController.Language.ENGLISH, LocaleController.Language.fromTag("en-US"))
        assertEquals(LocaleController.Language.PERSIAN, LocaleController.Language.fromTag("fa-IR"))
    }
}
