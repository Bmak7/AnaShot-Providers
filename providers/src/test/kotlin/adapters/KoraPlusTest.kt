package adapters

import app.anashot.api.*
import org.junit.Assert.*
import org.junit.Test

class KoraPlusTest {
    private val provider = KoraPlus()
    private val window = WindowUtc(0, 86_400_000)
    private fun row(status: String, id: String = "42", time: String = "1970-01-01T02:00:00+01:00") = """
        <section class="grp has-live"><img src="/img/cup.webp"><h2>الدوري</h2>
        <a class="m st-$status" href="/match/a-vs-b/x" data-id="$id" data-ko="$time">
        <span class="min" dir="ltr">90+4&#039;</span>
        <div class="tm"><img src="/img/home.webp"><span class="tn">A &amp; B</span></div>
        <div class="tm"><span class="tn">الرجاء</span></div>
        <span class="sc"><b>2</b></span><span class="sc"><b>0</b></span></a></section>
    """

    @Test fun parsesScoresBadgesAndTimeWithoutInferringPlayback() {
        provider.selfTest()
        val match = provider.parse(row("live"), window).single()
        assertEquals(Status.LIVE, match.status)
        assertEquals("web:https://www.kora.plus/tv/watch/42", match.eventRef)
        assertEquals(3_600_000L, match.kickoffUtc)
        assertEquals(94, match.minute)
        assertEquals(Team("A & B", "https://www.kora.plus/img/home.webp", 2), match.home)
        assertEquals(Team("الرجاء", goals = 0), match.away)
        assertEquals("الدوري", match.competition)
        assertEquals("https://www.kora.plus/img/cup.webp", match.leagueLogoUrl)
        assertFalse(match.hasStream)
        assertTrue(provider.resolve(match.eventRef).isEmpty())
    }

    @Test fun scheduledIgnoresPlaceholdersAndUnusableRows() {
        val page = row("ended","1") + row("postponed","2") + row("live","3","invalid") +
            row("scheduled","4","1970-01-02T00:00:00+00:00") + row("scheduled") + row("scheduled")
        val match = provider.parse(page, window).single()
        assertEquals(Status.SCHEDULED, match.status)
        assertNull(match.minute)
        assertNull(match.home.goals)
        assertFalse(match.hasStream)
    }

    @Test fun watchLinkRequiresLiveRowAndSameId() {
        val html = """
            <li class="tvm is-live" data-tv-id="42"><a href="/tv/watch/42">
            <li class="tvm is-live" data-tv-id="37"><a href="/tv/watch/99">
            <li class="tvm" data-tv-id="12"><a href="/tv/watch/12">
            <li class="tvm is-live" data-tv-id="20"><a href="https://other.invalid/tv/watch/20">
        """
        assertEquals(setOf("42"), provider.watchIds(html))
    }
}
