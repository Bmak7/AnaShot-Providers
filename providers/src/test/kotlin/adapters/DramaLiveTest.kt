package adapters

import app.anashot.api.Format
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class DramaLiveTest {
    private val provider = DramaLive()
    private val base = "https://example.org/tv/list.m3u".toHttpUrl()

    @Test fun startsWithNativeFgAndStillAcceptsCustomPlaylists() {
        provider.selfTest()
        assertTrue(provider.configured)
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

    @Test fun normalizesSavedLegacyFgLinks() {
        val codes = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor {
            val body = okio.Buffer().also { buffer -> it.request().body!!.writeTo(buffer) }.readUtf8()
            val payload = org.json.JSONObject(DramaLiveApi.decrypt(body))
            codes += payload.getString("KEY_ACTIVATED_TYPE")
            val response = if (it.request().url.encodedPath.endsWith("getSettings")) {
                org.json.JSONObject().put("result", 1)
            } else org.json.JSONObject().put("result", 0).put("live", org.json.JSONObject()
                .put("url", "https://example.org/live.m3u8").put("agent", "Mozilla"))
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(DramaLiveApi.encrypt(response.toString()).toResponseBody()).build()
        }.build()
        for (input in listOf("DemoABC1", "fgcode.org/DemoABC1", "https://fgcode.org/DemoABC1",
            "https://fgcode.store/link/api.php/get?code=DemoABC1")) {
            val configured = DramaLive(null, client).withEndpoint(input)
            assertEquals("https://example.org/live.m3u8", configured.resolve("channel:news").single().url)
        }
        assertTrue(codes.isNotEmpty())
        assertTrue(codes.all { it == "DemoABC1" })
        for (bad in listOf("https://fgcode.org/a#fragment", "https://user:pass@fgcode.org/a", "ftp://fgcode.org/a")) {
            assertTrue(runCatching { provider.withEndpoint(bad) }.isFailure)
        }
    }

    @Test fun preservesVlcAndEncodedPlaybackHeadersWithoutLeakingToNextChannel() {
        val data = provider.parse("""#EXTM3U
            #EXTINF:-1,One
            #EXTVLCOPT:http-user-agent=Drama Player/1
            #EXTVLCOPT:http-referrer=https://example.org/watch
            #EXTGRP:News
            https://example.org/live.m3u8|Origin=https%3A%2F%2Fexample.org
            #EXTINF:-1,Two
            https://example.org/two.m3u8
        """.trimIndent(), base)
        assertEquals(2, data.size)
        assertEquals("News", data.keys.first().group)
        assertEquals(mapOf("User-Agent" to "Drama Player/1", "Referer" to "https://example.org/watch",
            "Origin" to "https://example.org"), data.values.first().headers)
        assertTrue(data.values.last().headers.isEmpty())
        assertNull(data.keys.last().group)
    }

    @Test fun headerVariantsHaveDistinctReferences() {
        val data = provider.parse("""#EXTM3U
            #EXTINF:-1,One
            https://example.org/live.m3u8|User-Agent=One
            #EXTINF:-1,Two
            https://example.org/live.m3u8|User-Agent=Two
        """.trimIndent(), base)
        assertEquals(2, data.keys.map { it.ref }.distinct().size)
    }

    @Test fun rejectsInjectedOrUnsupportedHeadersAndDrmEntries() {
        for (suffix in listOf("Host=other.org", "User-Agent=bad%0D%0AX-Test%3Ayes", "User-Agent=%00", "bad", "User-Agent=%XY")) {
            assertTrue(provider.parse("#EXTM3U\n#EXTINF:0,Bad\nhttps://a.org/x|$suffix", base).isEmpty())
        }
        val data = provider.parse("""#EXTM3U
            #EXTINF:0,Unsupported DRM
            #KODIPROP:inputstream.adaptive.license_type=com.widevine.alpha
            https://example.org/drm.mpd
            #EXTINF:0,Supported
            https://example.org/live.m3u8
        """.trimIndent(), base)
        assertEquals("Supported", data.keys.single().name)
    }

    @Test fun rejectsFgPlayerReferencesAndErrorPages() {
        val fg = "https://fgcode.store/link/api.php/get?code=demo".toHttpUrl()
        assertTrue(provider.parse("#EXTM3U\n#EXTINF:0,Private\nprivate-channel-reference", fg).isEmpty())
        assertTrue(runCatching { provider.parse("#EXTM3Uerror\n", base) }.isFailure)
        assertTrue(provider.parse("\n\uFEFF#EXTM3U\n#EXTINF:0,News\nhttps://a.org/live.m3u8", base).isNotEmpty())
    }

    @Test fun coldResolutionLoadsPlaylistAndRejectsServerErrors() {
        var calls = 0
        var broken = false
        val body = "#EXTM3U\n#EXTINF:0,News\nhttps://example.org/live.m3u8"
        val client = OkHttpClient.Builder().addInterceptor {
            calls++
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body((if (broken) "<html>Server error</html>" else body).toResponseBody()).build()
        }.build()
        val ref = provider.parse(body, base).keys.single().ref
        val configured = DramaLive(null, client).withEndpoint(base.toString())
        assertEquals("https://example.org/live.m3u8", configured.resolve(ref).single().url)
        assertEquals(1, calls)
        configured.resolve(ref)
        assertEquals(1, calls)
        broken = true
        assertTrue(runCatching { configured.listChannels() }.isFailure)
    }
}
