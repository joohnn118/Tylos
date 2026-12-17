package com.udm

import com.udm.capture.UrlExtractor
import com.udm.network.NativeProxyController
import com.udm.network.ParsedProxyEndpoint
import com.udm.network.SiteProfileCodec
import com.udm.ui.MissingPartGapDetector
import com.udm.ui.NaturalFileNameSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyAndUtilitiesUnitTest {

    @Test
    fun parseEndpoint_extractsSchemeHostAndPortCleanly() {
        val plain = NativeProxyController.parseEndpoint("127.0.0.1:9")
        assertEquals(ParsedProxyEndpoint(mode = null, host = "127.0.0.1", port = 9), plain)

        val http = NativeProxyController.parseEndpoint("http://proxy.example.com:8080/some/path")
        assertEquals(
            ParsedProxyEndpoint(
                mode = NativeProxyController.Mode.HTTP,
                host = "proxy.example.com",
                port = 8080
            ),
            http
        )

        val socksWithAuth = NativeProxyController.parseEndpoint("socks5://alice:secret@10.0.0.2:1080")
        assertEquals(
            ParsedProxyEndpoint(
                mode = NativeProxyController.Mode.SOCKS5,
                host = "10.0.0.2",
                port = 1080
            ),
            socksWithAuth
        )

        val ipv6 = NativeProxyController.parseEndpoint("socks5://[::1]:1080")
        assertEquals(
            ParsedProxyEndpoint(
                mode = NativeProxyController.Mode.SOCKS5,
                host = "::1",
                port = 1080
            ),
            ipv6
        )

        assertNull(NativeProxyController.parseEndpoint("127.0.0.1:70000"))
        assertNull(NativeProxyController.parseEndpoint("proxy.example.com"))
        assertNull(NativeProxyController.parseEndpoint(""))
    }

    @Test
    fun proxyValidationAndSiteProfileHostNormalization() {
        assertTrue(NativeProxyController.isValidHostAndPort("127.0.0.1", 1080))
        assertTrue(NativeProxyController.isValidHostAndPort("[::1]", 8080))
        assertFalse(NativeProxyController.isValidHostAndPort("", 1080))
        assertFalse(NativeProxyController.isValidHostAndPort("127.0.0.1", 0))
        assertFalse(NativeProxyController.isValidHostAndPort("127.0.0.1", 65536))
        assertFalse(NativeProxyController.isValidHostAndPort("bad host", 8080))
        assertFalse(NativeProxyController.isValidHostAndPort("host/path", 8080))

        assertEquals("example.com", SiteProfileCodec.normalizeHost("https://www.Example.com:443/downloads/a.zip"))
        assertEquals("localhost", SiteProfileCodec.normalizeHost("http://localhost:8080"))
        assertEquals("", SiteProfileCodec.normalizeHost("not-a-domain"))
        assertEquals("", SiteProfileCodec.normalizeHost("bad host.com"))
    }

    @Test
    fun urlExtractor_trimsTrailingPunctuationAndKeepsBalancedParens() {
        val text = "Download (https://example.com/file_(1).zip), or magnet:?xt=urn:btih:ABCDEF1234567890."
        val urls = UrlExtractor.all(text)
        assertEquals(
            listOf(
                "https://example.com/file_(1).zip",
                "magnet:?xt=urn:btih:ABCDEF1234567890"
            ),
            urls
        )
    }

    @Test
    fun naturalSortAndMissingPartGapDetector() {
        val sorted = NaturalFileNameSort.sorted(
            listOf("file10.zip", "file2.zip", "file1.zip", "file02.zip")
        ) { it }
        assertEquals(listOf("file1.zip", "file2.zip", "file02.zip", "file10.zip"), sorted)

        val gaps = MissingPartGapDetector.find(
            listOf("Series.S01.ep01.mkv", "Series.S01.ep02.mkv", "Series.S01.ep04.mkv", "Series.S01.ep06.mkv")
        )
        assertEquals(listOf(3, 5), gaps)

        assertEquals(emptyList<Int>(), MissingPartGapDetector.find(listOf("movie.mp4", "notes.pdf")))
    }
}
