package adapters

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DramaLiveRelayTest {
    private val client = OkHttpClient()
    @After fun closeRelay() = DramaLiveRelay.close()

    @Test fun servesNestedPlaylistsAndPreservesSegmentRangesHeadersAndSignedQueries() {
        MockWebServer().use { upstream ->
            val calls = CopyOnWriteArrayList<RecordedRequest>()
            upstream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    calls += request
                    return when (request.requestUrl!!.encodedPath) {
                        "/master.html" -> MockResponse().setHeader("Content-Type", "text/html").setBody("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nk9x_sub.html\n")
                        "/sub.html" -> MockResponse().setBody("#EXTM3U\n#EXT-X-MAP:URI=\"k9x_init.mp4\"\n#EXTINF:10,\nk9x_chunk.js?sig=example\n")
                        "/chunk.js" -> MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-5/10").setBody("2345")
                        "/init.mp4" -> MockResponse().setBody("init")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            upstream.start()
            val url = DramaLiveRelay.register(upstream.url("/master.html"), mapOf("User-Agent" to "Drama UA", "Referer" to "https://site.example/"),
                JSONObject().put("k9x_", ""), client)
            val master = get(url)
            assertTrue(master.startsWith("#EXTM3U"))
            assertFalse(master.contains("k9x_"))
            val sub = get(master.lines().first { it.startsWith("http://") })
            val init = Regex("URI=\"([^\"]+)\"").find(sub)!!.groupValues[1]
            assertEquals("init", get(init))
            val media = sub.lines().first { it.startsWith("http://") }
            client.newCall(Request.Builder().url(media).header("Range", "bytes=2-5").build()).execute().use { response ->
                assertEquals(206, response.code)
                assertEquals("bytes 2-5/10", response.header("Content-Range"))
                assertEquals("2345", response.body!!.string())
            }
            assertTrue(calls.all { it.getHeader("User-Agent") == "Drama UA" && it.getHeader("Referer") == "https://site.example/" })
            assertEquals("/chunk.js?sig=example", calls.last().path)
            assertEquals("bytes=2-5", calls.last().getHeader("Range"))
            assertEquals(404, code(url.substringBeforeLast('/') + "/unknown"))
            assertEquals(416, code(url, "bytes=0-1,3-4"))
        }
    }

    @Test fun stripsOriginCredentialsAcrossRedirectsAndUsesFinalManifestBase() {
        MockWebServer().use { upstream ->
            val calls = CopyOnWriteArrayList<RecordedRequest>()
            upstream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    calls += request
                    return if (request.path == "/start") MockResponse().setResponseCode(302)
                        .setHeader("Location", "http://localhost:${upstream.port}/new/index.m3u8")
                    else if (request.path == "/new/index.m3u8") MockResponse().setBody("#EXTM3U\n#EXTINF:10,\nk9x_chunk.ts\n")
                    else MockResponse().setBody("segment")
                }
            }
            upstream.start()
            val url = DramaLiveRelay.register(upstream.url("/start").newBuilder().host("127.0.0.1").build(), mapOf("Authorization" to "fixture", "Cookie" to "fixture=1"),
                JSONObject().put("k9x_", ""), client)
            val playlist = get(url)
            assertEquals("segment", get(playlist.lines().first { it.startsWith("http://") }))
            assertEquals("fixture", calls.first().getHeader("Authorization"))
            assertTrue(calls.drop(1).all { it.getHeader("Authorization") == null && it.getHeader("Cookie") == null })
            assertEquals("/new/chunk.ts", calls.last().path)
        }
    }

    @Test fun unknownRoutesNeverBecomeAnOpenProxyAndHeadHasNoBody() {
        MockWebServer().use { upstream ->
            upstream.enqueue(MockResponse().setBody("#EXTM3U\n"))
            val url = DramaLiveRelay.register(upstream.url("/index"), emptyMap(), JSONObject(), client)
            assertEquals(404, code("http://127.0.0.1:${url.toHttpUrl().port}/https://example.org/"))
            client.newCall(Request.Builder().url(url).head().build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("", it.body!!.string())
                assertEquals("8", it.header("Content-Length"))
            }
        }
    }

    private fun get(url: String) = client.newCall(Request.Builder().url(url).build()).execute().use {
        assertEquals(200, it.code); it.body!!.string()
    }
    private fun code(url: String, range: String? = null) = client.newCall(Request.Builder().url(url).apply {
        range?.let { header("Range", it) }
    }.build()).execute().use { it.code }
}
