package adapters

import app.anashot.api.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** Public KoraPlus scoreboard. Its TV player needs a browser, never a native stream resolver. */
class KoraPlus : ScoresOnly {
    override val id = "koraplus"
    override val version = 1
    private val origin = "https://www.kora.plus"
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).followSslRedirects(false).build()
    }

    override fun selfTest() {
        check(watchIds("""<li class="tvm is-live" data-tv-id="7"><a href="/tv/watch/7">""") == setOf("7"))
    }

    override fun resolve(eventRef: String) = emptyList<Stream>()

    private fun page(path: String, offset: Int): String {
        val request = Request.Builder().url(origin + path).header("Cookie", "kp_tz=$offset").build()
        return client.newCall(request).execute().use { response ->
            check(response.isSuccessful && response.request.url.host == "www.kora.plus")
            val source = checkNotNull(response.body).source()
            check(!source.request(3L * 1024 * 1024)) { "KoraPlus page too large" }
            source.readUtf8()
        }
    }

    override fun listMatches(windowUtc: WindowUtc): List<Match> {
        val zone = TimeZone.getDefault()
        val offset = zone.getOffset(windowUtc.start) / 60_000
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = zone }.format(Date(windowUtc.start))
        val html = page("/matches/$day", offset)
        check(html.contains("""class="feed"""")) { "KoraPlus schedule unavailable" }
        val matches = parse(html, windowUtc)
        if (matches.none { it.status == Status.LIVE || it.status == Status.BREAK }) return matches
        // A TV listing failure should never remove the score feed.
        val available = try { watchIds(page("/tv", offset)) } catch (_: Exception) { emptySet() }
        return matches.map {
            if (it.status != Status.SCHEDULED && it.eventRef.substringAfterLast('/') in available)
                it.copy(hasStream = true)
            else it
        }
    }

    private val watch = Regex("""<li\b[^>]*class="tvm is-live"[^>]*data-tv-id="([0-9]+)"[^>]*>\s*<a\b[^>]*href="/tv/watch/([0-9]+)"""")
    internal fun watchIds(html: String) = watch.findAll(html).mapNotNull {
        it.groupValues[1].takeIf { id -> id == it.groupValues[2] }
    }.toSet()

    private val groups = Regex("""<section\b[^>]*class="grp\b[^"]*"[^>]*>(.*?)</section>""", RegexOption.DOT_MATCHES_ALL)
    private val rows = Regex("""<a\b[^>]*class="m st-([a-z-]+)[^"]*"[^>]*>.*?</a>""", RegexOption.DOT_MATCHES_ALL)
    private val number = Regex("""data-id="([0-9]+)"""")
    private val kickoff = Regex("""data-ko="(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)([+-]\d\d):(\d\d)"""")
    private val title = Regex("""<h2[^>]*>([^<]+)</h2>""")
    private val teams = Regex("""<div class="tm"[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
    private val name = Regex("""<span class="tn"[^>]*>([^<]+)</span>""")
    private val image = Regex("""<img\b[^>]*\bsrc="(/img/[A-Za-z0-9_./-]+)"""")
    private val scores = Regex("""<span class="sc"[^>]*>\s*<b>(\d*)</b>""")
    private val minute = Regex("""class="min"[^>]*>(\d{1,3})(?:\+(\d{1,2}))?""")

    private fun String.plain() = trim().replace("&#039;", "'").replace("&#39;", "'")
        .replace("&quot;", "\"").replace("&nbsp;", " ").replace("&amp;", "&")

    private fun logo(part: String) = image.find(part)?.groupValues?.get(1)?.let { origin + it }

    internal fun parse(html: String, window: WindowUtc): List<Match> {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).apply { isLenient = false }
        val result = mutableListOf<Match>()
        for (group in groups.findAll(html)) {
            val section = group.groupValues[1]
            val competition = title.find(section)?.groupValues?.get(1)?.plain()
            val crest = logo(section.substringBefore("<h2").substringBefore("class=\"flag\""))
            for (row in rows.findAll(section)) {
                val status = when (row.groupValues[1]) {
                    "scheduled" -> Status.SCHEDULED
                    "live" -> Status.LIVE
                    "ht", "break" -> Status.BREAK
                    else -> continue
                }
                val text = row.value
                val ref = number.find(text)?.groupValues?.get(1) ?: continue
                val stamp = kickoff.find(text)?.groupValues ?: continue
                val start = try { format.parse(stamp[1] + stamp[2] + stamp[3])?.time }
                    catch (_: java.text.ParseException) { null } ?: continue
                if (start >= window.end || (start < window.start && status == Status.SCHEDULED)) continue
                val live = status != Status.SCHEDULED
                val goals = if (live) scores.findAll(text).map { it.groupValues[1].toIntOrNull() }.toList() else emptyList()
                val sides = teams.findAll(text).mapIndexedNotNull { index, team ->
                    val label = name.find(team.value)?.groupValues?.get(1)?.plain()
                    if (label.isNullOrBlank()) null else Team(label, logo(team.value), goals.getOrNull(index))
                }.toList()
                if (sides.size != 2) continue
                val elapsed = if (live) minute.find(text)?.groupValues?.let {
                    it[1].toInt() + (it[2].toIntOrNull() ?: 0)
                } else null
                result += Match(
                    eventRef = "web:$origin/tv/watch/$ref", home = sides[0], away = sides[1],
                    competition = competition, leagueLogoUrl = crest, kickoffUtc = start,
                    status = status, minute = elapsed, hasStream = false
                )
            }
        }
        return result.distinctBy { it.eventRef }
    }
}
