package adapters

import app.anashot.api.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ParsingTest {
    private val window = WindowUtc(0, Long.MAX_VALUE)

    @Test fun yacineEventAndHiddenEntry() {
        val root = JSONObject("""{"data":[
            {"id":2863227706,"team_1":{"name":"A"},"team_2":{"name":"B"},"champions":"Cup",
            "start_time":1795544100,"status":"live"},
            {"id":2,"team_1":{"name":"B"},"team_2":{"name":"A"},"is_hide":1,"status":"live"}
        ]}""")
        val event = Yacine().parse(root, window).single()
        assertEquals("2863227706", event.eventRef)
        assertEquals(1795544100000L, event.kickoffUtc)
        assertNull(event.home.goals)
        assertNull(event.minute)
    }

    @Test fun oscarNeedsUniqueChannelAndPreservesZero() {
        val row = JSONObject("""{"id":57,"status":"live","channel_name":"Sport","home_team":{"name":"A"},
            "away_team":{"name":"B"},"home_goals":0,"away_goals":1}""")
        val channel = JSONObject("""{"id":2,"name":"SPORT"}""")
        val adapter = Oscar()
        val match = adapter.parse(listOf(row), listOf(channel), window).single()
        assertEquals("57:2", match.eventRef)
        assertEquals(0, match.home.goals)
        assertNull(match.kickoffUtc)
        assertTrue(adapter.parse(listOf(row), listOf(channel, channel), window).isEmpty())
        assertTrue(adapter.parse(listOf(row), emptyList(), window).isEmpty())
    }

    @Test fun noStatusWithoutTimingEvidence() {
        val row = JSONObject("""{"start_time":100}""")
        fun event() = row.event("a", Team("A"), Team("B"), null, window, now = 150_000)
        assertNull(event())
        row.put("end_time", 200)
        assertEquals(Status.LIVE, event()?.status)
        row.put("status", "finished")
        assertNull(event())
    }

    @Test fun playbackFormatsAndRestrictions() {
        val row = JSONObject("""{"url":"https://example.org/1.mpd?token=demo",
            "headers":{"referer":"custom"},"referer":"fallback"}""")
        assertEquals(Format.DASH, row.stream()?.format)
        assertEquals(mapOf("referer" to "custom"), row.stream()?.headers)
        assertNull(row.put("premium_only", true).stream())
        assertNull(JSONObject("""{"url":"file:///sdcard/1.m3u8"}""").stream())
    }
}
