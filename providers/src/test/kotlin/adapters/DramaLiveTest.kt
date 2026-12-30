package adapters

import app.anashot.api.Format
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class DramaLiveTest {
    private val provider = DramaLive()
    private val base = "https://example.org/tv/list.m3u".toHttpUrl()

    @Test fun requiresUserPlaylist() {
        provider.selfTest()
        assertFalse(provider.configured)
        assertTrue(provider.listChannels().isEmpty())
        assertTrue(provider.withEndpoint("DemoABC1").configured)
        assertTrue(provider.withEndpoint(base.toString()).configured)
        for (bad in listOf("", "a&b", "http://example.org/", "https://user:pass@example.org/")) {
            assertTrue(runCatching { provider.withEndpoint(bad) }.isFailure)
        }
    }

    @Test fun parsesGroupsLogosAndStreams() {
        val data = provider.parse("""#EXTM3U
            #EXTINF:-1 group-title="News, TV" tvg-logo="https://example.org/a.png",أخبار
            #EXTVLCOPT:network-caching=100
            live.m3u8?token=example
            #EXTINF:-1 tvg-name="Sports",
            https://example.org/live.mpd
        """.trimIndent(), base)
        val first = data.keys.first()
        assertEquals("News, TV", first.group)
        assertEquals("أخبار", first.name)
        assertEquals("https://example.org/a.png", first.logoUrl)
        assertEquals("Sports", data.keys.last().name)
        assertEquals(64, first.ref.length)
        assertEquals("https://example.org/tv/live.m3u8?token=example", data.values.first().url)
        assertEquals(listOf(Format.HLS, Format.DASH), data.values.map { it.format })
    }

    @Test fun rejectsErrorPagesAndUnsafeUrls() {
        assertTrue(runCatching { provider.parse("<html>Error", base) }.isFailure)
        assertTrue(provider.parse("\uFEFF#EXTM3U\n#EXTINF:0,Bad\nfile:///x\n#EXTINF:0,Unsupported\nhttps://a.org/x|auth=x", base).isEmpty())
        assertTrue(provider.parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=42\nvariant.m3u8", base).isEmpty())
    }
}
