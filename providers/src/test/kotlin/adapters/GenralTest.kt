package adapters

import adapters.GenralApi.Companion.servers
import adapters.GenralApi.Companion.value
import app.anashot.api.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class GenralTest {
    private val now = 1_794_000_000_000L
    private val window = WindowUtc(now - 3_600_000, now + 86_400_000)

    @Test fun offlineSelfTestAndEndpointConfigurationUseApiV2() {
        val provider = Genral()
        provider.selfTest()
        assertEquals("genraltv", provider.id)
        assertEquals(2, provider.version)
        assertTrue(provider.configured)
        provider.withEndpoint("https://catalog.example/genral/api/v3").selfTest()
        for (base in listOf("http://catalog.example/api", "https://user:password@catalog.example/api")) {
            try { provider.withEndpoint(base); fail("Invalid override accepted") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun existingCatalogTokenProtocolUsesInstallationAndTimeWindow() {
        assertEquals("ffc4a28016e99725f9355b2d917b701d15cf07a5e60024c91eba8da12d8f7e2b",
            GenralApi.token("test-installation", 1_794_000_000))
        assertEquals(GenralApi.token("a", 1_794_000_000), GenralApi.token("a", 1_794_000_299))
        assertNotEquals(GenralApi.token("a", 1_794_000_000), GenralApi.token("a", 1_794_000_300))
        assertNotEquals(GenralApi.token("a", 1_794_000_000), GenralApi.token("b", 1_794_000_000))
    }

    @Test fun encryptedCatalogAndServerEnvelopesRetainPaginationAndArabic() {
        val json = """{"data":[{"id":7,"title":"قناة عربية"}],"nextPage":"https://catalog.example/opaque?cursor=xyz"}"""
        val page = GenralApi.decodePage(JSONObject().put("data", encrypt(json)).toString())
        assertEquals("قناة عربية", page.rows.single().value("title"))
        assertEquals("https://catalog.example/opaque?cursor=xyz", page.next)
        assertEquals(json, GenralApi.unwrap(JSONObject.quote(encrypt(json))))
        val rows = """[{"name":"HD","url":"https://cdn.example/master.m3u8"}]"""
        for (value in listOf(JSONArray(rows), rows, encrypt(rows))) {
            assertEquals("HD", JSONObject().put("servers", value).servers().single().value("name"))
        }
        for (bad in listOf("{\"message\":\"Access Denied\"}", "<html>verify</html>", "null")) {
            try { GenralApi.decodePage(bad); fail("Rejected response accepted") } catch (_: IOException) { }
        }
    }

    @Test fun matchMetadataAndScoresHaveStableOpaqueReferences() {
        val row = match().put("status", "1H").put("home_goals", 1).put("away_goals", 0).put("elapsed", 37)
        val provider = Genral()
        val before = provider.parse(listOf(row), window, now).single()
        assertEquals("match:m99", before.eventRef)
        assertEquals("ريال مدريد", before.home.name)
        assertEquals("برشلونة", before.away.name)
        assertEquals("https://images.example/rm.png", before.home.badgeUrl)
        assertEquals("الدوري الإسباني", before.competition)
        assertEquals("beIN 1 FHD", before.channel)
        assertEquals("عصام الشوالي", before.commentary)
        assertEquals(Status.LIVE, before.status)
        assertEquals(37, before.minute)
        assertEquals(1, before.home.goals)
        assertTrue(before.hasStream)
        val after = provider.parse(listOf(row.put("home_goals", 2)), window, now).single()
        assertEquals(before.eventRef, after.eventRef)
        assertEquals(2, after.home.goals)
        row.remove("id")
        val fallback = Genral.identity(row, true)
        row.put("home_goals", 3).put("servers", JSONArray())
        assertEquals(fallback, Genral.identity(row, true))
    }

    @Test fun kickoffAloneDoesNotInventLiveScoresOrMinute() {
        val row = match().put("start_time", now / 1000 - 60).put("home_goals", 0).put("away_goals", 0).put("minute", 1)
        val fixture = Genral().parse(listOf(row), window, now).single()
        assertEquals(Status.SCHEDULED, fixture.status)
        assertNull(fixture.home.goals)
        assertNull(fixture.minute)
        row.put("end_time", now / 1000 + 3600)
        assertEquals(Status.LIVE, Genral().parse(listOf(row), window, now).single().status)
    }

    @Test fun finishedHiddenLockedMalformedAndOutOfWindowMatchesAreFiltered() {
        val rows = listOf(match().put("status", "FT"), match().put("is_hide", 1),
            match().put("locked", true), match().put("premium_only", true),
            match().put("ft_name", ""), match().put("id", "../bad"),
            match().put("end_time", now / 1000), match().put("start_time", window.end / 1000))
        assertTrue(Genral().parse(rows, window, now).isEmpty())
        val drm = match().put("servers", JSONArray().put(JSONObject()
            .put("url", "https://cdn.example/a.mpd").put("scheme", "clearkey")))
        assertFalse(Genral().parse(listOf(drm), window, now).single().hasStream)
    }

    @Test fun wallClockParsingSupportsArabicDigitsWithoutInventingInvalidTimes() {
        val actual = Genral.parseClock("٢٢:٠٥", now)!!
        val calendar = Calendar.getInstance().apply { timeInMillis = actual }
        assertEquals(22, calendar.get(Calendar.HOUR_OF_DAY))
        assertEquals(5, calendar.get(Calendar.MINUTE))
        assertNull(Genral.parseClock("25:90", now))
        assertNull(Genral.parseClock("22:05 junk", now))
    }

    @Test fun channelsPaginationGroupsFreshResolutionAndIdentitySurviveReload() {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val server = MockWebServer()
        var resolution = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val url = request.requestUrl!!
                val body = when {
                    url.encodedPath.endsWith("/settings/app.php") -> """[{"user_agent":"Player UA"}]"""
                    url.queryParameter("from") == "categories" -> """[{"key":"bein","title":"Sports","logo":"https://images.example/group.png"}]"""
                    url.queryParameter("cursor") == "2" -> """[{"id":2,"title":"Second","key":"bein"}]"""
                    url.queryParameter("from") == "channels" -> {
                        resolution++
                        JSONObject().put("data", JSONArray()
                            .put(JSONObject().put("id", 1).put("title", "beIN Sports 1 HD").put("key", "bein")
                                .put("servers", JSONArray().put(JSONObject().put("name", "HD")
                                    .put("url", "https://cdn.example/live$resolution.m3u8")
                                    .put("headers", """{"Cookie":"session=a","Referer":"https://watch.example/"}"""))))
                            .put(JSONObject().put("id", 3).put("title", "Locked").put("locked", true)))
                            .put("nextPage", server.url("/api/get/?cursor=2").toString()).toString()
                    }
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse().setBody(body)
            }
        }
        server.start()
        val directory = Files.createTempDirectory("genral-identity").toFile()
        try {
            fun provider() = Genral(GenralApi(overrideBase = server.url("/api").toString().trimEnd('/')))
                .also { it.initStorage(directory); it.selfTest() }
            val first = provider()
            val channels = first.listChannels()
            assertEquals(listOf("channel:1", "channel:2"), channels.map { it.ref })
            assertEquals("Sports", channels[0].group)
            assertEquals("https://images.example/group.png", channels[0].logoUrl)
            val a = first.resolve("channel:1").single()
            val b = first.resolve("channel:1").single()
            assertNotEquals(a.url, b.url)
            assertEquals(Format.HLS, a.format)
            assertEquals("Player UA", a.headers["User-Agent"])
            assertEquals("session=a", a.headers["Cookie"])
            provider().listChannels()
            val ids = requests.mapNotNull { it.getHeader("x-app-id") }.toSet()
            assertEquals(1, ids.size)
            assertTrue(requests.all { !it.getHeader("x-v3-token").isNullOrBlank() })
            val count = requests.size
            assertTrue(first.resolve("channel:../bad").isEmpty())
            assertTrue(first.resolve("movie:1").isEmpty())
            assertEquals(count, requests.size)
        } finally { server.shutdown(); directory.deleteRecursively() }
    }

    @Test fun discoveryFindsHttpsApiAndDoesNotAuthenticateBootstrapOrOtherOrigins() {
        val requests = CopyOnWriteArrayList<okhttp3.Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests += req
            val body = if (req.url.host == "bootstrap.example") "<p id='url_v3'>https://catalog.example/</p>"
                else "[]"
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val api = GenralApi(client, bootstrapUrl = "https://bootstrap.example/start")
        api.page(Genral.MATCHES)
        assertNull(requests[0].header("x-v3-token"))
        assertEquals("/genral/api/v3/matches/", requests[1].url.encodedPath)
        assertNotNull(requests[1].header("x-v3-token"))
        try { api.page("https://other.example/matches/"); fail("Authentication escaped origin") }
        catch (_: IllegalArgumentException) { }
        assertEquals(2, requests.size)
    }

    @Test fun escapedHeadersKeepUtf8AndNeverExposePlayerControlFlags() {
        val row = JSONObject().put("url", "https://cdn.example/master.m3u8")
            .put("headers", """{\"user-agent\":\"Test UA\",\"referer\":\"https:\\/\\/site.example\\/\",\"use-p2p\":\"true\"}""")
        val headers = GenralResolver.headers(row)
        assertEquals("Test UA", headers["User-Agent"])
        assertEquals("https://site.example/", headers["Referer"])
        assertFalse(GenralApi.safeHeader("Referer", "https://example/\r\nInjected: yes"))
        assertFalse(GenralResolver(GenralApi()).supported(row.put("scheme", "widevine")))
        row.remove("scheme")
        row.put("headers", JSONObject().put("use-replace", true))
        assertFalse(GenralResolver(GenralApi()).supported(row))
    }

    @Test fun oneBrokenServerDoesNotHideWorkingVariantsAndStaticEmbedsResolve() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = when {
                req.url.encodedPath.endsWith("app.php") -> """[{"user_agent":"Default"}]"""
                req.url.encodedPath == "/embed.html" -> "<video><source src='/live.m3u8'></video>"
                else -> "[]"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val api = GenralApi(client, overrideBase = "https://catalog.example/api")
        val rows = listOf(
            JSONObject().put("url", "javascript:bad"),
            JSONObject().put("url", "https://cdn.example/embed.html").put("name", "HD"),
            JSONObject().put("url", "https://cdn.example/a.mpd").put("name", "DASH")
                .put("headers", JSONObject().put("User-Agent", "Specific").put("use-p2p", true)),
            JSONObject().put("url", "https://cdn.example/drm.mpd").put("scheme", "clearkey")
        )
        val streams = GenralResolver(api).resolve(rows)
        assertEquals(listOf(Format.HLS, Format.DASH), streams.map { it.format })
        assertEquals("https://cdn.example/live.m3u8", streams[0].url)
        assertEquals("Specific", streams[1].headers["User-Agent"])
        assertFalse(streams.any { it.headers.keys.any { key -> key.startsWith("use-") } })
    }

    @Test fun existingMultiHostAndSignedRoutesPreserveServerParameters() {
        val urls = GenralResolver.multiUrls("/b1/mono.json", "192.0.2.1", "public-config-key",
            "https://one.example|https://two.example|javascript:bad")
        assertEquals(2, urls.size)
        assertTrue(urls.all { it.contains("ip=192.0.2.1") && it.contains("token=") })
        assertTrue(GenralResolver.multiUrls("//other.example/a", "x", "k", "https://one.example").isEmpty())
        val signed = GenralResolver.signedUrl("https://cdn.example", "b7", "192.0.2.1", "stream-key", 10_000, "nonce")
        assertTrue(signed.startsWith("https://cdn.example/b7/index.m3u8?token="))
        assertTrue(signed.contains("-nonce-20500-9700"))
        assertTrue(signed.endsWith("remote=192.0.2.1"))
    }

    @Test fun repairArabicMojibakeRecoversCp1252ControlByteAndLowercasedKeys() {
        assertEquals("اون_تايم", Genral.repairArabicMojibake("Ø§ÙˆÙ†_ØªØ§ÙŠÙ…"))
        assertEquals("الرابعة_الرياضية", Genral.repairArabicMojibake("Ø§Ù„Ø±Ø§Ø¨Ø¹Ø©_Ø§Ù„Ø±ÙŠØ§Ø¶ÙŠØ©"))
        assertEquals("قنوات_اطفال", Genral.repairArabicMojibake("Ù‚Ù†ÙˆØ§Øª_Ø§Ø·Ù\u0081Ø§Ù„"))
        assertEquals("كاس_الامم_الافريقية_(african_nations_cup)",
            Genral.repairArabicMojibake("ÙƒØ§Ø³_Ø§Ù„Ø§Ù…Ù…_Ø§Ù„Ø§Ù\u0081Ø±ÙŠÙ‚ÙŠØ©_(african_nations_cup)"))
        assertEquals("قنوات_الكاس", Genral.repairArabicMojibake("ù‚ù†ùˆø§øª_ø§ù„ùƒø§ø³"))
        assertEquals("قنوات_كويتية", Genral.repairArabicMojibake("ù‚ù†ùˆø§øª_ùƒùˆùšøªùšø©"))
        assertEquals("Sports", Genral.repairArabicMojibake("Sports"))
        assertEquals("الرياضية", Genral.repairArabicMojibake("الرياضية"))
    }

    private fun match() = JSONObject("""{"id":"m99","ft_name":"ريال مدريد","st_name":"برشلونة","ft_logo":"https://images.example/rm.png","st_logo":"https://images.example/fcb.png","champion":"الدوري الإسباني","channel":"beIN 1 FHD","commentator":"عصام الشوالي","start_time":1794001800,"servers":[{"name":"FHD","url":"https://cdn.example/live.m3u8"}]}""")

    private fun encrypt(text: String): String {
        val iv = ByteArray(16) { it.toByte() }
        val key = MessageDigest.getInstance("SHA-256").digest("yNPSFW@;Au,!ir%2".toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return Base64Compat.encode(iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8)))
    }
}
