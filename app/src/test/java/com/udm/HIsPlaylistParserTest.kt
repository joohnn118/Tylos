package com.udm

import com.udm.download.HlsPlaylist
import com.udm.download.HlsPlaylistParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsPlaylistParserTest {

    @Test
    fun isHlsUrl_detectsExtensionsQueriesAndMimeTypes() {
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/live/master.m3u8"))
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/stream.m3u8?token=abc"))
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/play?format=m3u8&id=9"))
        assertTrue(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/video", "application/vnd.apple.mpegurl; charset=utf-8"))
        assertFalse(HlsPlaylistParser.isHlsUrl("https://cdn.example.com/video.mp4", "video/mp4"))
        assertFalse(HlsPlaylistParser.isHlsUrl("", null))
    }

    @Test
    fun parseMasterPlaylist_sortsByResolutionThenBandwidthAndResolvesUrls() {
        val manifest = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e"
            low/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.640028"
            high/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
            /abs/mid.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080
            high_pro/index.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse("https://cdn.example.com/vod/master.m3u8", manifest)
        assertTrue(parsed is HlsPlaylist.Master)
        val master = parsed as HlsPlaylist.Master

        assertEquals(4, master.variants.size)
        assertEquals("https://cdn.example.com/vod/high_pro/index.m3u8", master.variants[0].url)
        assertEquals("1080p", master.variants[0].qualityLabel)
        assertEquals("https://cdn.example.com/vod/high/index.m3u8", master.variants[1].url)
        assertEquals("https://cdn.example.com/abs/mid.m3u8", master.variants[2].url)
        assertEquals("720p", master.variants[2].qualityLabel)
        assertEquals("https://cdn.example.com/vod/low/index.m3u8", master.variants[3].url)
    }

    @Test
    fun parseMediaPlaylist_handlesMapByteRangesAesKeyAndSequence() {
        val manifest = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="720@0"
            #EXT-X-KEY:METHOD=AES-128,URI="keys/enc.key",IV=0x00000000000000000000000000000001
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:1000@720
            media.m4s
            #EXTINF:5.5,
            #EXT-X-BYTERANGE:2000
            media.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse("https://cdn.example.com/stream/playlist.m3u8", manifest)
        assertTrue(parsed is HlsPlaylist.Media)
        val media = parsed as HlsPlaylist.Media

        assertFalse(media.isLive)
        assertEquals("https://cdn.example.com/stream/init.mp4", media.initMapUrl)
        assertEquals(0L, media.initMapByteRangeStart)
        assertEquals(720L, media.initMapByteRangeLength)
        assertEquals(2, media.segments.size)

        val seg0 = media.segments[0]
        assertEquals(0, seg0.index)
        assertEquals(100L, seg0.mediaSequence)
        assertEquals("AES-128", seg0.encryptionMethod)
        assertEquals("https://cdn.example.com/stream/keys/enc.key", seg0.keyUri)
        assertEquals("0x00000000000000000000000000000001", seg0.keyIvHex)
        assertEquals(720L, seg0.byteRangeStart)
        assertEquals(1000L, seg0.byteRangeLength)

        val seg1 = media.segments[1]
        assertEquals(1, seg1.index)
        assertEquals(101L, seg1.mediaSequence)
        assertEquals(1720L, seg1.byteRangeStart)
        assertEquals(2000L, seg1.byteRangeLength)
    }

    @Test
    fun parsePlaylist_marksLiveWhenEndlistMissingAndRejectsNonM3u() {
        val liveManifest = """
            #EXTM3U
            #EXTINF:4.0,
            chunk_1.ts
        """.trimIndent()

        val media = HlsPlaylistParser.parse("https://cdn.example.com/live.m3u8", liveManifest) as? HlsPlaylist.Media
        assertNotNull(media)
        assertTrue(media!!.isLive)

        assertNull(HlsPlaylistParser.parse("https://cdn.example.com/bad.m3u8", "<html>Not a playlist</html>"))
    }
}
