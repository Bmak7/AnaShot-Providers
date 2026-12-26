package adapters

import app.anashot.api.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ParsingTest {
    private val window = WindowUtc(0, Long.MAX_VALUE)

    private fun xorEncrypt(json: String, timestamp: String = "1797883200"): String {
        val key = ("c!xZj+N9&G@Ev@vw" + timestamp).toByteArray(Charsets.UTF_8)
        val input = json.toByteArray(Charsets.UTF_8)
        val out = ByteArray(input.size) { (input[it].toInt() xor key[it % key.size].toInt()).toByte() }
        return Base64Compat.encode(out)
    }

    @Test
    fun base64CompatRoundTripStandardAndUrlSafe() {
        val sample = "AnaShot-Yacine-Oscar-\u0645\u0628\u0627\u0634\u0631-123".toByteArray(Charsets.UTF_8)
        assertArrayEquals(sample, Base64Compat.decode(Base64Compat.encode(sample)))
        assertArrayEquals(sample, Base64Compat.decode(Base64Compat.encode(sample, urlSafeNoPad = true)))
    }

    @Test
    fun yacineParsesLiveArabicEventsWithoutExplicitStatus() {
        val now = 1797884000_000L // inside start..end window
        val root = JSONObject(
            """{"data":[
                {
                  "id":"3122718715883277458",
                  "team_1":{"name":"اتلتيك بلباو","logo":"https://img.example/a.png"},
                  "team_2":{"name":"ريال بيتيس","logo":"https://img.example/b.png"},
                  "champions":"الدوري الإسباني",
                  "channel":"beIN SPORTS 2",
                  "commentary":"باسم الزير",
                  "start_time":1797883200,
                  "end_time":1797890400
                },
                {
                  "id":"2",
                  "team_1":{"name":"Hidden"},
                  "team_2":{"name":"Match"},
                  "is_hide":1,
                  "start_time":1797883200,
                  "end_time":1797890400
                }
            ]}"""
        )
        val match = Yacine().parse(root, window, now).single()
        assertEquals("event:3122718715883277458", match.eventRef)
        assertEquals(Status.LIVE, match.status)
        assertEquals("الدوري الإسباني", match.competition)
        assertEquals("beIN SPORTS 2", match.channel)
        assertEquals("باسم الزير", match.commentary)
        assertEquals("https://img.example/a.png", match.home.badgeUrl)
        assertEquals("https://img.example/b.png", match.away.badgeUrl)
        assertTrue(match.hasStream)
    }

    @Test
    fun yacineDecodesXorResponsesAndPreservesUtf8HeadersEndToEnd() {
        val server = MockWebServer()
        val utf8Referer = "http://yacinneeee.live\u2060\u200d\u3164"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = when {
                    path.endsWith("/events") -> """{"data":[{"id":"77","team_1":{"name":"تشيلسي"},"team_2":{"name":"استون فيلا"},"champions":"البريميرليغ","channel":"beIN SPORTS 1","commentary":"حفيظ دراجي","start_time":1797883200,"end_time":1797890400}]}"""
                    path.endsWith("/categories") -> """{"data":[{"id":"4","name":"beIN SPORTS (1080P)","child_count":0}]}"""
                    path.endsWith("/categories/4/channels") -> """{"data":[{"id":"1424","name":"beIN SPORTS 1","logo":"https://img.example/b1.png"}]}"""
                    path.endsWith("/channel/1424") || path.endsWith("/event/77") ->
                        """{"data":[{"name":"Multi","format":"custom_live","expires":3600,"url":"http://cdn.example/live.m3u8","headers":{"Referer":"$utf8Referer","User-Agent":"Chrome/150"}},{"name":"Alt","url":"http://www.elahmad.coo/stream.m3u8"}]}"""
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("t", "1797883200")
                    .setBody(xorEncrypt(body, "1797883200"))
            }
        }
        server.start()
        try {
            val base = server.url("/api").toString().trimEnd('/')
            val yacine = Yacine(YacineApi(OkHttpClient(), overrideBase = base))
            val channels = yacine.listChannels()
            assertEquals(1, channels.size)
            assertEquals("beIN SPORTS 1", channels[0].name)
            assertEquals("beIN SPORTS (1080P)", channels[0].group)
            assertEquals("https://img.example/b1.png", channels[0].logoUrl)

            val streams = yacine.resolve(channels[0].ref)
            assertEquals(2, streams.size)
            assertEquals("http://cdn.example/live.m3u8", streams[0].url)
            assertEquals(Format.HLS, streams[0].format)
            assertEquals(utf8Referer, streams[0].headers["Referer"])
            assertEquals("http://www.elahmad.com/stream.m3u8", streams[1].url)
            assertEquals(YacineApi.API_USER_AGENT, streams[1].headers["User-Agent"])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun yacineRoutingTriesFallbackSchemeOnPrimaryHostBeforeDeadHosts() {
        val routing = YacineRouting(
            OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"schema_version":1,"revision":2,"api_host":null,"api_scheme":"http","catalog_scheme":"https","playback_scheme":"http","refresh_seconds":60}"""
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }.build()
        )
        val ordered = routing.bases(listOf("https://def60.example/api", "https://dead.example/api"), "/channel/123")
        assertEquals(
            listOf(
                "http://def60.example/api",
                "https://def60.example/api",
                "http://dead.example/api",
                "https://dead.example/api"
            ),
            ordered
        )
    }

    @Test
    fun yacineApiSeparatesCatalogAndPlaybackRemoteConfigApps() {
        val seenPackages = mutableListOf<String>()
        val seenUrls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            seenUrls += url
            val pkg = req.header("X-Android-Package")
            if (pkg != null) seenPackages += pkg
            val (code, body, timestamp) = when {
                url.contains("installations") -> Triple(
                    200,
                    """{"fid":"testfid123456789012345","authToken":{"token":"tok-$pkg","expiresIn":"3600s"}}""",
                    null
                )
                url.contains("firebase:fetch") && pkg == "ver3.ycntivi.off" -> Triple(
                    200,
                    """{"state":"UPDATE","entries":{"defaults":"cat.example/api"}}""",
                    null
                )
                url.contains("firebase:fetch") && pkg == "com.ytv.pronew" -> Triple(
                    200,
                    """{"state":"UPDATE","entries":{"defaults":"play.example/api"}}""",
                    null
                )
                url.contains("yacine-config.json") -> Triple(
                    200,
                    """{"schema_version":1,"revision":3,"api_host":null,"api_scheme":"http","catalog_scheme":"https","playback_scheme":"http","refresh_seconds":60}""",
                    null
                )
                url == "https://cat.example/api/events" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"id":"77","team_1":{"name":"A"},"team_2":{"name":"B"}}]}"""),
                    "1797883200"
                )
                url == "http://play.example/api/channel/1424" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"name":"HD","url":"http://cdn.example/live.m3u8"}]}"""),
                    "1797883200"
                )
                else -> Triple(404, "not found", null)
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Not Found")
                .apply { if (timestamp != null) header("t", timestamp) }
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val api = YacineApi(
            baseClient = client,
            routingConfigUrl = "https://routing.example/yacine-config.json",
            installationsUrl = "https://fb.example/installations",
            remoteConfigUrl = "https://fb.example/firebase:fetch"
        )

        val events = api.get("/events")
        assertNotNull(events)
        assertEquals("https://cat.example/api", api.activeBaseUrl)
        assertTrue("ver3.ycntivi.off" in seenPackages)

        val channel = api.get("/channel/1424")
        assertNotNull(channel)
        assertEquals("http://play.example/api", api.activePlaybackBaseUrl)
        assertEquals("https://cat.example/api", api.activeBaseUrl)
        assertTrue("com.ytv.pronew" in seenPackages)
        assertTrue("https://cat.example/api/events" in seenUrls)
        assertTrue("http://play.example/api/channel/1424" in seenUrls)
    }

    @Test
    fun yacineApiSelfHealsWhenCatalogHostIsPoisonedAndUsesHttpsPlaybackHost() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val pkg = req.header("X-Android-Package")
            val (code, body, ts) = when {
                url.contains("installations") -> Triple(
                    200,
                    """{"fid":"testfid123456789012345","authToken":{"token":"tok-$pkg","expiresIn":"3600s"}}""",
                    null
                )
                url.contains("firebase:fetch") && pkg == "ver3.ycntivi.off" -> Triple(
                    200,
                    """{"state":"UPDATE","entries":{"defaults":"poison.example/api"}}""",
                    null
                )
                url.contains("firebase:fetch") && pkg == "com.ytv.pronew" -> Triple(
                    200,
                    """{"state":"UPDATE","entries":{"defaults":"live.example/api"}}""",
                    null
                )
                url.contains("yacine-config.json") -> Triple(
                    200,
                    """{"schema_version":1,"revision":9,"catalog_host":"poison.example","playback_host":"stale.example","catalog_scheme":"https","playback_scheme":"http","refresh_seconds":30}""",
                    null
                )
                url == "https://poison.example/api/categories" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"id":153,"name":"هذه النسخة ليست الاصلية"},{"id":156,"name":"www.yacineapk.tv"}]}"""),
                    "1797883200"
                )
                url == "https://poison.example/api/events" -> Triple(
                    200,
                    xorEncrypt("""{"data":[]}"""),
                    "1797883200"
                )
                url == "https://live.example/api/categories" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"id":4,"name":"beIN SPORTS (1080P)","child_count":0}]}"""),
                    "1797883200"
                )
                url == "https://live.example/api/events" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"id":"99","team_1":{"name":"A"},"team_2":{"name":"B"}}]}"""),
                    "1797883200"
                )
                else -> Triple(403, "forbidden", null)
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Forbidden")
                .apply { if (ts != null) header("t", ts) }
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val api = YacineApi(
            baseClient = client,
            routingConfigUrl = "https://routing.example/yacine-config.json",
            installationsUrl = "https://fb.example/installations",
            remoteConfigUrl = "https://fb.example/firebase:fetch"
        )

        val cats = api.get("/categories")
        assertNotNull(cats)
        assertEquals("beIN SPORTS (1080P)", cats!!.getJSONArray("data").getJSONObject(0).getString("name"))
        assertEquals("https://live.example/api", api.activeBaseUrl)

        val events = api.get("/events")
        assertNotNull(events)
        assertEquals(1, events!!.getJSONArray("data").length())
    }

    @Test
    fun yacineRoutingParsesRev9CatalogPlaybackHostsAndPreservesFirebaseCandidates() {
        val routing = YacineRouting(
            OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{
                            "schema_version": 1,
                            "revision": 9,
                            "api_host": null,
                            "api_scheme": "http",
                            "catalog_host": "def112.ycnapi.com",
                            "catalog_scheme": "https",
                            "playback_host": "de918871.ycnapi.com",
                            "playback_scheme": "http",
                            "refresh_seconds": 30,
                            "recovery": {
                                "enabled": true,
                                "catalog_backups": ["catbak.example"],
                                "playback_backups": ["playbak.example"]
                            }
                        }""".toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }.build()
        )

        val catalogBases = routing.bases(listOf("https://stale.example/api"), playback = false)
        assertEquals("https://def112.ycnapi.com/api", catalogBases.first())
        assertTrue("https://catbak.example/api" in catalogBases)
        assertTrue("https://stale.example/api" in catalogBases)

        val playbackBases = routing.bases(
            listOf("http://de873810.ycnapi.com/api", "http://active.example/api", "http://fallback.example/api"),
            playback = true
        )
        assertEquals("http://de873810.ycnapi.com/api", playbackBases.first())
        assertTrue("http://de918871.ycnapi.com/api" in playbackBases)
        assertTrue("http://playbak.example/api" in playbackBases)
        assertTrue(playbackBases.indexOf("http://de873810.ycnapi.com/api") < playbackBases.indexOf("http://de918871.ycnapi.com/api"))
    }

    @Test
    fun yacineApiForceRefreshesWhenCachedPlaybackHostRotates() {
        var rotated = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val (code, body, timestamp) = when {
                url.contains("installations") -> Triple(
                    200,
                    """{"fid":"testfid123456789012345","authToken":{"token":"tok","expiresIn":"3600s"}}""",
                    null
                )
                url.contains("firebase:fetch") -> Triple(
                    200,
                    if (!rotated) """{"state":"UPDATE","entries":{"defaults":"oldplay.example/api"}}"""
                    else """{"state":"UPDATE","entries":{"defaults":"newplay.example/api"}}""",
                    null
                )
                url.contains("yacine-config.json") -> Triple(
                    200,
                    """{"schema_version":1,"revision":9,"api_host":null,"api_scheme":"http","catalog_scheme":"https","playback_scheme":"http","refresh_seconds":30}""",
                    null
                )
                url == "http://oldplay.example/api/channel/1424" && !rotated -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"name":"HD","url":"http://cdn.example/old.m3u8"}]}"""),
                    "1797883200"
                )
                url == "http://newplay.example/api/channel/1424" && rotated -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"name":"HD","url":"http://cdn.example/new.m3u8"}]}"""),
                    "1797883200"
                )
                else -> Triple(404, "gone", null)
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Not Found")
                .apply { if (timestamp != null) header("t", timestamp) }
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val api = YacineApi(
            baseClient = client,
            routingConfigUrl = "https://routing.example/yacine-config.json",
            installationsUrl = "https://fb.example/installations",
            remoteConfigUrl = "https://fb.example/firebase:fetch"
        )

        assertNotNull(api.get("/channel/1424"))
        assertEquals("http://oldplay.example/api", api.activePlaybackBaseUrl)

        // Simulate rapid mid-session domain rotation well within the normal TTL window.
        rotated = true
        val afterRotation = api.get("/channel/1424")
        assertNotNull(afterRotation)
        assertEquals("http://newplay.example/api", api.activePlaybackBaseUrl)
    }

    @Test
    fun yacineRoutingParsesObjectBackupsPrefersDirectOverWorkersAndSignsPrivateRouter() {
        var seenClient: String? = null
        var seenTs: String? = null
        var seenSig: String? = null
        val secret = "0123456789abcdef0123456789abcdef"
        val nowMs = 1_798_000_000_000L

        val routing = YacineRouting(
            client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                seenClient = req.header("X-AnaShot-Client")
                seenTs = req.header("X-AnaShot-Ts")
                seenSig = req.header("X-AnaShot-Sig")
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{
                            "schema_version": 1,
                            "revision": 14,
                            "api_host": null,
                            "api_scheme": "http",
                            "catalog_host": "yacine-catalog.example.workers.dev",
                            "catalog_scheme": "https",
                            "playback_host": "de918871.ycnapi.com",
                            "playback_scheme": "http",
                            "refresh_seconds": 60,
                            "recovery": {
                                "enabled": true,
                                "catalog_backups": [{"host": "xxx99.ycnapi.com", "scheme": "https"}],
                                "playback_backups": [{"host": "pb2.ycnapi.com", "scheme": "http"}]
                            }
                        }""".toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }.build(),
            configUrl = "https://public.example/yacine-config.json",
            clock = { nowMs },
            privateRouterUrl = "https://private.example/v1/rt",
            privateRouterSecret = secret,
            clientId = "anashot"
        )

        val catalogBases = routing.bases(listOf("https://fallback.example/api"), playback = false)
        assertEquals("anashot", seenClient)
        assertEquals("1798000000", seenTs)
        assertEquals(YacineRouting.hmacSha256Hex(secret, "anashot:1798000000:/v1/rt"), seenSig)
        assertEquals("https://xxx99.ycnapi.com/api", catalogBases.first())
        assertTrue(catalogBases.indexOf("https://xxx99.ycnapi.com/api") < catalogBases.indexOf("https://yacine-catalog.example.workers.dev/api"))

        val playbackBases = routing.bases(listOf("http://fb.example/api"), playback = true)
        assertTrue("http://pb2.ycnapi.com/api" in playbackBases)
    }

    @Test
    fun yacineSelfHealsStaleCatalogIdsViaHandshakeAndOnTapRematch() {
        var rotatedIds = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val (code, body, ts) = when {
                url.contains("installations") -> Triple(
                    200,
                    """{"fid":"testfid123456789012345","authToken":{"token":"tok","expiresIn":"3600s"}}""",
                    null
                )
                url.contains("firebase:fetch") -> Triple(
                    200,
                    """{"state":"UPDATE","entries":{"defaults":"play.example/api"}}""",
                    null
                )
                url.contains("yacine-config.json") -> Triple(
                    200,
                    """{"schema_version":1,"revision":14,"catalog_host":"stale-cat.example","catalog_scheme":"https","playback_host":"play.example","playback_scheme":"http","refresh_seconds":60,"recovery":{"catalog_backups":[{"host":"fresh-cat.example","scheme":"https"}]}}""",
                    null
                )
                url == "https://stale-cat.example/api/categories" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"id":"1","name":"beIN SPORTS (1080P)","child_count":0}]}"""),
                    "1797883200"
                )
                url == "https://stale-cat.example/api/categories/1/channels" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"id":"111","name":"beIN SPORTS 1"}]}"""),
                    "1797883200"
                )
                url == "https://fresh-cat.example/api/categories" -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"id":"2","name":"beIN SPORTS (1080P)","child_count":0}]}"""),
                    "1797883200"
                )
                url == "https://fresh-cat.example/api/categories/2/channels" -> Triple(
                    200,
                    xorEncrypt(
                        if (!rotatedIds) """{"data":[{"id":"222","name":"beIN SPORTS 1"}]}"""
                        else """{"data":[{"id":"333","name":"beIN SPORTS 1"}]}"""
                    ),
                    "1797883200"
                )
                url == "http://play.example/api/channel/111" -> Triple(404, "404 page not found", null)
                url == "http://play.example/api/channel/222" && !rotatedIds -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"name":"Multi","url":"http://cdn.example/live222.m3u8"}]}"""),
                    "1797883200"
                )
                url == "http://play.example/api/channel/222" && rotatedIds -> Triple(404, "404 page not found", null)
                url == "http://play.example/api/channel/333" && rotatedIds -> Triple(
                    200,
                    xorEncrypt("""{"data":[{"name":"Multi","url":"http://cdn.example/live333.m3u8"}]}"""),
                    "1797883200"
                )
                else -> Triple(404, "not found", null)
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Not Found")
                .apply { if (ts != null) header("t", ts) }
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val api = YacineApi(
            baseClient = client,
            routingConfigUrl = "https://routing.example/yacine-config.json",
            installationsUrl = "https://fb.example/installations",
            remoteConfigUrl = "https://fb.example/firebase:fetch"
        )
        val provider = Yacine(api)

        // 1. Handshake catches stale-cat.example returning 404 on playback and switches to fresh-cat.example
        val channels = provider.listChannels()
        assertEquals(1, channels.size)
        assertEquals("channel:222", channels.first().ref)
        assertEquals("https://fresh-cat.example/api", api.activeBaseUrl)

        // 2. Mid-session ID rotation (222 -> 333): tapping old channel:222 self-heals on the same tap!
        rotatedIds = true
        val streams = provider.resolve("channel:222")
        assertEquals(1, streams.size)
        assertEquals("http://cdn.example/live333.m3u8", streams.first().url)
    }

    @Test
    fun yacinePersistsAndRestoresStateAcrossInstances() {
        var installCalls = 0
        val tempDir = java.io.File.createTempFile("yacine-state-test", "").apply {
            delete()
            mkdirs()
        }
        try {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val (code, body, ts) = when {
                    url.contains("installations") -> {
                        installCalls++
                        Triple(
                            200,
                            """{"fid":"persistedfid1234567890","authToken":{"token":"persisted-tok","expiresIn":"3600s"}}""",
                            null
                        )
                    }
                    url.contains("firebase:fetch") -> Triple(
                        200,
                        """{"state":"UPDATE","entries":{"defaults":"saved-play.example/api"}}""",
                        null
                    )
                    url.contains("yacine-config.json") -> Triple(
                        200,
                        """{"schema_version":1,"revision":14,"catalog_host":"saved-cat.example","catalog_scheme":"https","playback_host":"saved-play.example","playback_scheme":"http","refresh_seconds":60}""",
                        null
                    )
                    url == "https://saved-cat.example/api/events" -> Triple(
                        200,
                        xorEncrypt("""{"data":[{"id":"1","team_1":{"name":"A"},"team_2":{"name":"B"}}]}"""),
                        "1797883200"
                    )
                    url == "http://saved-play.example/api/channel/99" -> Triple(
                        200,
                        xorEncrypt("""{"data":[{"name":"HD","url":"http://cdn.example/live.m3u8"}]}"""),
                        "1797883200"
                    )
                    else -> Triple(404, "not found", null)
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .apply { if (ts != null) header("t", ts) }
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()

            val firstApi = YacineApi(
                baseClient = client,
                routingConfigUrl = "https://routing.example/yacine-config.json",
                installationsUrl = "https://fb.example/installations",
                remoteConfigUrl = "https://fb.example/firebase:fetch"
            )
            val firstProvider = Yacine(firstApi)
            firstProvider.initStorage(tempDir)
            assertNotNull(firstApi.get("/events"))
            assertNotNull(firstApi.get("/channel/99"))
            firstApi.demoteCatalogBase("https://bad-worker.example/api")
            val installsAfterFirst = installCalls
            assertTrue(installsAfterFirst >= 1)

            // Cold-start second instance pointing to the same storage directory
            val secondApi = YacineApi(
                baseClient = client,
                routingConfigUrl = "https://routing.example/yacine-config.json",
                installationsUrl = "https://fb.example/installations",
                remoteConfigUrl = "https://fb.example/firebase:fetch"
            )
            Yacine(secondApi).initStorage(tempDir)
            assertEquals("https://saved-cat.example/api", secondApi.activeBaseUrl)
            assertEquals("http://saved-play.example/api", secondApi.activePlaybackBaseUrl)
            // Firebase installation should be reused without re-registering
            assertNotNull(secondApi.get("/channel/99"))
            assertEquals(installsAfterFirst, installCalls)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun oscarParsesKickoffTsNsStatusAndScoresOnlyFallback() {
        val now = 1797850000_000L
        val scheduledWithChannel = JSONObject(
            """{"id":112363,"status":"NS","kickoff_ts":1797883200,"home_goals":0,"away_goals":0,
                "league_name":"الدوري الإنجليزي","league_logo":"https://img.example/epl.webp",
                "channel_name":"beIN Sports 1",
                "home_team":{"name":"تشيلسي","logo":"/uploads/t1.webp"},
                "away_team":{"name":"أستون فيلا","logo":"/uploads/t2.webp"}}"""
        )
        val scheduledNoChannel = JSONObject(
            """{"id":191327,"status":"NS","kickoff_ts":1797864300,"home_goals":0,"away_goals":0,
                "league_name":"الدوري السعودي",
                "channel_name":null,
                "home_team":{"name":"الرياض"},
                "away_team":{"name":"الهلال"}}"""
        )
        val liveWithElapsed = JSONObject(
            """{"id":99,"status":"1H","kickoff_ts":1797848000,"elapsed":37,"home_goals":1,"away_goals":0,
                "channel_name":"beIN Sports 1",
                "home_team":{"name":"A"},"away_team":{"name":"B"}}"""
        )
        val channel = JSONObject("""{"id":63,"name":"BEIN SPORTS 1"}""")
        val adapter = Oscar(OscarApi(overrideBase = "https://api.example"))
        val parsed = adapter.parse(listOf(scheduledWithChannel, scheduledNoChannel, liveWithElapsed), listOf(channel), window, now)
        assertEquals(3, parsed.size)

        val m0 = parsed[0]
        assertEquals("match:112363:63", m0.eventRef)
        assertTrue(m0.hasStream)
        assertEquals(Status.SCHEDULED, m0.status)
        assertNull(m0.home.goals)
        assertEquals(1797883200_000L, m0.kickoffUtc)
        assertEquals("https://api.example/uploads/t1.webp", m0.home.badgeUrl)

        val m1 = parsed[1]
        assertEquals("scores:191327", m1.eventRef)
        assertFalse(m1.hasStream)
        assertEquals(Status.SCHEDULED, m1.status)
        assertTrue(adapter.resolve(m1.eventRef).isEmpty())

        val m2 = parsed[2]
        assertEquals(Status.LIVE, m2.status)
        assertEquals(1, m2.home.goals)
        assertEquals(0, m2.away.goals)
        assertEquals(37, m2.minute)
    }

    @Test
    fun oscarResolvesCssHlsStreamsFiltersWarningAndDecryptsV3() {
        val adapter = Oscar()
        val warning = JSONObject("""{"url":"https://cdn.example/Al-Hekaya/Al-Hekaya-S01-EP001/720p/index.css"}""")
        assertNull(adapter.resolvedStream(warning, JSONObject()))

        val valid = JSONObject(
            """{"deep_link":"tdmvideo://play?url=https%3A%2F%2Fwatch.example%2F1427.css%3Ft%3D1&ua=OSCARTV2021&cookies=ot%3Dabc","quality":"720p","server":"HD"}"""
        )
        val stream = adapter.resolvedStream(valid, JSONObject().put("quality", "720p"))!!
        assertEquals("https://watch.example/1427.css?t=1", stream.url)
        assertEquals(Format.HLS, stream.format)
        assertEquals("OSCARTV2021", stream.headers["User-Agent"])
        assertEquals("ot=abc", stream.headers["Cookie"])

        // Verify V3 AES-256-GCM decrypt roundtrip with Base64Compat
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val req = okhttp3.Request.Builder().url("https://api.example/api/v3/resolve.php").build()
        val headers = OscarApi.signedHeaders(req, byteArrayOf(), kp, "dev-1", "1700000000", "nonce123")
        assertTrue(headers.getValue("X-Sig-V3").startsWith("ecdsa="))

        val secret = ByteArray(32) { it.toByte() }
        val keyId = headers.getValue("X-Key-Id")
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
        val respKey = mac.doFinal("oscar-resp-v1|$keyId|nonce123|1700000000".toByteArray(Charsets.UTF_8))
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val aad = "oscar-aad".toByteArray(Charsets.UTF_8)
        val plain = """{"status":"success","data":{"url":"https://stream.example/live.css"}}"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(respKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val out = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val enc = JSONObject()
            .put("iv", Base64Compat.encode(iv))
            .put("aad", Base64Compat.encode(aad))
            .put("ciphertext", Base64Compat.encode(out.copyOfRange(0, out.size - 16)))
            .put("tag", Base64Compat.encode(out.copyOfRange(out.size - 16, out.size)))
            .toString()
        assertEquals(plain, OscarApi.decryptResponse(enc, secret, keyId, "nonce123", "1700000000"))
    }
}
