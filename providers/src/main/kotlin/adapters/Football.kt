package adapters

import app.anashot.api.*
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Public soccer scoreboard. Rights to video are independent of scores. */
class Football : ScoresOnly {
    override val id = "football"
    override val version = 1
    override fun selfTest() = Unit
    override fun resolve(eventRef: String) = emptyList<Stream>()

    override fun listMatches(windowUtc: WindowUtc): List<Match> = parse(
        getJson("https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard?limit=200"), windowUtc
    )

    internal fun parse(feed: JSONObject, window: WindowUtc): List<Match> {
        val utc = TimeZone.getTimeZone("UTC")
        val clock = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).apply {
            timeZone = utc
            isLenient = false
        }
        return feed.getJSONArray("events").rows().mapNotNull { event ->
            val id = event.text("id") ?: return@mapNotNull null
            val game = event.optJSONArray("competitions")?.optJSONObject(0) ?: return@mapNotNull null
            val sides = game.optJSONArray("competitors")?.rows() ?: return@mapNotNull null
            val status = event.optJSONObject("status") ?: return@mapNotNull null
            val type = status.optJSONObject("type") ?: return@mapNotNull null
            val state = when {
                type.flag("completed") -> return@mapNotNull null
                type.text("name") == "STATUS_HALFTIME" -> Status.BREAK
                type.text("state") == "in" -> Status.LIVE
                type.text("name") == "STATUS_SCHEDULED" -> Status.SCHEDULED
                else -> return@mapNotNull null
            }
            val date = event.text("date")?.takeIf { it.endsWith("Z") } ?: return@mapNotNull null
            val start = runCatching { clock.parse(date)?.time }.getOrNull() ?: return@mapNotNull null
            if (start >= window.end || (start < window.start && state == Status.SCHEDULED)) return@mapNotNull null
            fun side(role: String): Team? {
                val row = sides.singleOrNull { it.text("homeAway") == role } ?: return null
                val team = row.optJSONObject("team") ?: return null
                val name = team.text("shortDisplayName") ?: team.text("displayName") ?: return null
                return Team(name, team.text("logo"), row.text("score")?.toIntOrNull()?.takeUnless { state == Status.SCHEDULED })
            }
            Match(id, side("home") ?: return@mapNotNull null, side("away") ?: return@mapNotNull null,
                game.text("altGameNote") ?: "Football", start, status = state,
                minute = status.text("displayClock")?.takeWhile(Char::isDigit)?.toIntOrNull()?.takeIf { it in 1..150 })
        }
    }
}
