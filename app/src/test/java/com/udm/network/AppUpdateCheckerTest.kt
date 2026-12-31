package com.udm.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun detectsNewerPatchMinorAndMajorVersions() {
        assertTrue(AppUpdateChecker.isNewerVersion("2.1.2", "2.1.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("2.2.0", "2.1.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("3.0.0", "2.9.9"))
    }

    @Test
    fun handlesPrefixesWhitespaceAndMultiDigitSegments() {
        assertTrue(AppUpdateChecker.isNewerVersion("v2.2.0", "2.1.1"))
        assertTrue(AppUpdateChecker.isNewerVersion(" V2.10.0 ", "2.2.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("2.2.0", "2.10.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("V2.1.1", "v2.1.1"))
    }

    @Test
    fun handlesDifferentSegmentLengths() {
        assertTrue(AppUpdateChecker.isNewerVersion("2.2", "2.1.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("2.1.1.1", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("2.1", "2.1.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("2.1.0", "2.1"))
    }

    @Test
    fun rejectsEqualOrOlderVersions() {
        assertFalse(AppUpdateChecker.isNewerVersion("2.1.1", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("2.1.0", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.9.9", "2.0.0"))
    }

    @Test
    fun handlesPreReleaseSuffixesSafely() {
        assertTrue(AppUpdateChecker.isNewerVersion("2.2.0", "2.2.0-rc1"))
        assertFalse(AppUpdateChecker.isNewerVersion("2.2.0-rc1", "2.2.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("2.2.0-rc2", "2.2.0-rc1"))
    }

    @Test
    fun rejectsMalformedOrEmptyVersionTags() {
        assertFalse(AppUpdateChecker.isNewerVersion("", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("   ", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("latest", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("v2.1.beta", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("-1.0.0", "2.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("2.2.0", "invalid"))
    }
}