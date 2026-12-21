package adapters

import app.anashot.api.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ExtensionTest {
    @Test fun schedulesUseHomeSideAndDoNotInventVideo() {
        val data = JSONObject("""{"events":[{"id":"7","date":"2026-12-21T20:00Z",
          "status":{"type":{"state":"in"},"displayClock":"42'"},
          "competitions":[{"altGameNote":"League","competitors":[
            {"homeAway":"away","score":"1","team":{"displayName":"Away"}},
            {"homeAway":"home","score":"0","team":{"displayName":"Home"}}]}]}]}""")
        val provider = Football()
        val match = provider.parse(data, WindowUtc(0, Long.MAX_VALUE)).single()
        assertEquals("Home", match.home.name)
        assertEquals(0, match.home.goals)
        assertEquals(42, match.minute)
        assertTrue(provider.resolve(match.eventRef).isEmpty())
        assertTrue(provider.parse(data, WindowUtc(0, 123)).isEmpty())
    }

    @Test fun configurableFeedsAndHiddenChannels() {
        val yacine = Yacine()
        for (provider in listOf(yacine, Oscar())) {
            val configured = provider.withEndpoint("https://example.org/api") as ConfigurableFeed
            configured.selfTest()
            assertTrue(configured.configured)
            assertNotSame(configured, provider)
        }
        val data = JSONObject("""{"data":[{"id":4,"title":"Sport"},{"id":7,"is_hide":1,"title":"Hidden"}]}""")
        assertEquals(Channel("channel:4", "Sport", "TV"), yacine.channels(data, "TV").single())
    }

    @Test fun stationsResolveOnlyKnownReferences() {
        val provider = Sports()
        provider.selfTest()
        assertTrue(provider.resolve("unknown").isEmpty())
        for (channel in provider.listChannels()) assertEquals(Format.HLS, provider.resolve(channel.ref).single().format)
    }
}
