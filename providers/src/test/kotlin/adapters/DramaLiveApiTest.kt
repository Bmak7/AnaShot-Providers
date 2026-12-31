package adapters

import app.anashot.api.Format
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DramaLiveApiTest {
    @After fun closeRelay() = DramaLiveRelay.close()
    private fun fixture(test: (DramaLiveApi, MutableList<Pair<String, JSONObject>>) -> Unit,
                        handler: (String, JSONObject) -> JSONObject) {
        val received = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val data = JSONObject(DramaLiveApi.decrypt(request.body.readUtf8()))
                    received += request.path!! to data
                    return MockResponse().setResponseCode(201).setBody(" \t\r\n" + DramaLiveApi.encrypt(handler(request.path!!, data).toString()))
                }
            }
            server.start()
            test(DramaLiveApi(client = OkHttpClient(), live = server.url("/live/").toString(),
                redirect = server.url("/redirect/").toString(), settings = null), received)
        }
    }
    private fun ok(key: String, value: Any) = JSONObject().put("result", 0).put(key, value)

    @Test fun boundedCatalogInterleavesGroupsRatherThanHidingOtherCountries() = fixture(test = { api, requests ->
        val channels = api.channels()
        assertEquals(2000, channels.size)
        assertEquals(listOf("Group 1", "Group 2"), channels.take(2).map { it.group })
        assertEquals(2000, channels.map { it.ref }.distinct().size)
        assertEquals(channels, api.channels())
        requests.forEach { (_, data) ->
            assertEquals("232425", data.getString("KEY_ACTIVATED_TYPE"))
            assertEquals("189", data.getString("version_name"))
        }
        assertEquals(3, requests.size)
    }) { path, data ->
        if (path.endsWith("getliveTopics")) ok("live_topics", JSONArray().apply {
            repeat(2) { put(JSONObject().put("id_topic", "g${it + 1}").put("name_topic", "Group ${it + 1}")) }
        }) else ok("live", JSONArray().apply { repeat(1100) {
            put(JSONObject().put("id_live", "${data.getString("topic")}_$it").put("name", "News $it"))
        } })
    }

    @Test fun freshResolutionReadsBackupsAndDoesNotInventHiddenServers() = fixture(test = { api, received ->
        val result = api.resolve("channel:live_tv_beinsport1")
        assertEquals(listOf("HD", "Server 3"), result.map { it.quality })
        assertEquals("Custom UA", result[0].headers["User-Agent"])
        assertEquals("https://site.example/", result[0].headers["Referer"])
        assertEquals(Format.HLS, result[0].format)
        assertEquals(2, received.size)
        assertTrue(api.resolve("../../bad").isEmpty())
    }) { path, _ ->
        if (path.endsWith("getLiveAllStreamsById")) {
            val advanced = JSONObject().put("url", "https://cdn.example/HD.m3u8").put("agent", "Ignored")
                .put("description", "HD").put("headers", JSONObject().put("User-Agent", "Custom UA").put("Referer", "https://site.example/"))
            ok("live", JSONObject().put("url", ".LS.V2cycle").put("agent", "redirect")
                .put("backup", "$advanced -- advanced -;- https://cdn.example/SD.m3u8 -- Backup UA -;- "))
        } else ok("data", JSONObject().put("url", ".LS.V2cycle").put("agent", "redirect"))
    }

    @Test fun apiErrorsRemainErrorsInsteadOfAnEmptyWorkingCatalog() = fixture(test = { api, _ ->
        try { api.channels(); fail("Expected provider error") }
        catch (error: java.io.IOException) { assertEquals("Service unavailable", error.message) }
    }) { _, _ -> JSONObject().put("result", 2).put("message", JSONObject().put("en", "Service unavailable")) }

    @Test fun refreshesEndpointsFromSettingsAndDoesNotMixPlaylistAndApiTraffic() {
        MockWebServer().use { server ->
            val paths = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    paths += request.path!!
                    val root = if (request.path == "/config/getSettings") ok("settings", JSONObject().put("serverSettingsModel",
                        JSONObject().put("live_url", server.url("/new/")).put("redirect_url", server.url("/new-redirect/"))))
                    else ok("live", JSONObject().put("url", "https://cdn.example/live.m3u8").put("agent", "Mozilla"))
                    return MockResponse().setBody(DramaLiveApi.encrypt(root.toString()))
                }
            }
            server.start()
            val api = DramaLiveApi(settings = server.url("/config/").toString())
            assertEquals(1, api.resolve("channel:news").size)
            assertEquals(1, api.resolve("channel:news").size)
            assertEquals(listOf("/config/getSettings", "/new/getLiveAllStreamsById", "/new/getLiveAllStreamsById"), paths)
        }
    }

    @Test fun declaredHtmlHlsReturnsAnOrdinaryStreamSupportedByExistingHosts() = fixture(test = { api, _ ->
        val stream = api.resolve("channel:news").single()
        assertEquals(Format.HLS, stream.format)
        assertEquals("https://cdn.example/index.html", stream.url)
    }) { _, _ -> ok("live", JSONObject().put("agent", "advanced").put("url", JSONObject()
        .put("url", "https://cdn.example/index.html").put("mediatype", "hls").toString())) }

    @Test fun unsupportedDrmDescriptorDoesNotDiscardItsDirectBackup() = fixture(test = { api, _ ->
        assertEquals("https://cdn.example/plain.m3u8", api.resolve("channel:news").single().url)
    }) { _, _ -> ok("live", JSONObject().put("agent", "advanced").put("url", JSONObject()
        .put("url", "https://cdn.example/protected.mpd").put("drm", JSONObject()).toString())
        .put("backup", "https://cdn.example/plain.m3u8 -- Mozilla -;- ")) }

    @Test fun webOnlyDescriptorsDoNotReachTheNativePlayer() = fixture(test = { api, _ ->
        assertEquals("https://cdn.example/plain.m3u8", api.resolve("channel:news").single().url)
    }) { _, _ -> ok("live", JSONObject().put("url", "https://www.youtube.com/@news/live").put("agent", "Mozilla")
        .put("backup", "https://site.example/player.html -- Mozilla -;- https://cdn.example/plain.m3u8 -- Mozilla -;- ")) }

    @Test fun limitsCatalogRequestsToTheLeadingCategories() = fixture(test = { api, requests ->
        assertEquals(12, api.channels().size)
        assertEquals(13, requests.size)
    }) { path, data ->
        if (path.endsWith("getliveTopics")) ok("live_topics", JSONArray().apply {
            repeat(30) { put(JSONObject().put("id_topic", "g$it").put("name_topic", "Group $it")) }
        }) else ok("live", JSONArray().put(JSONObject().put("id_live", data.getString("topic")).put("name", "Channel")))
    }

    @Test fun rateLimitsPreventSubsequentRequestsUntilRetryAfter() {
        val future = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            .format(java.util.Date(System.currentTimeMillis() + 3600_000))
        for (retry in listOf("3600", future)) MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", retry))
            server.start()
            val api = DramaLiveApi(live = server.url("/").toString(), settings = null)
            repeat(2) {
                assertTrue(runCatching { api.resolve("channel:news") }.exceptionOrNull() is java.io.IOException)
            }
            assertEquals(1, server.requestCount)
        }
    }
}
