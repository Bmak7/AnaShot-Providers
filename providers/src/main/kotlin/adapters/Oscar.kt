package adapters

import app.anashot.api.*
import org.json.JSONObject

class Oscar(base: String = oscarBase) : Feed("oscar", base) {
    override fun withEndpoint(httpsBase: String) = Oscar(httpsBase)

    private fun rows() = request("/channels/?page=1&limit=200").getJSONArray("data").rows()
        .filterNot { it.flag("locked") || it.flag("premium_only") || it.flag("is_hide") }

    override fun listChannels() = rows().mapNotNull { row ->
        val id = row.number("id") ?: return@mapNotNull null
        Channel("channel:$id", row.text("name") ?: return@mapNotNull null, row.text("category_name"))
    }.distinctBy { it.ref }

    override fun listMatches(windowUtc: WindowUtc): List<Match> {
        val rows = request("/v2/home.php?app_version=18").getJSONObject("data")
            .getJSONArray("sections").rows().filter { it.text("section_type") == "today_matches" }
            .flatMap { it.getJSONArray("items").rows() }
        if (rows.isEmpty()) return emptyList()
        return parse(rows, rows(), windowUtc)
    }

    internal fun parse(rows: List<JSONObject>, channels: List<JSONObject>, window: WindowUtc): List<Match> {
        val index = channels.groupBy { it.text("name")?.lowercase() }
        return rows.mapNotNull { row ->
            val channel = row.text("channel_name")?.lowercase() ?: return@mapNotNull null
            val target = index[channel]?.singleOrNull()?.number("id") ?: return@mapNotNull null
            val id = row.text("id") ?: return@mapNotNull null
            row.event("$id:$target", row.team("home_team", "home_goals"), row.team("away_team", "away_goals"),
                row.text("league_name"), window)
        }
    }

    override fun resolve(eventRef: String): List<Stream> {
        val channel = eventRef.substringAfterLast(':').toInt()
        val rows = request("/v3/channels/show.php?id=$channel").getJSONObject("data").getJSONArray("streams")
        return rows.rows().mapNotNull { row ->
            if (row.flag("locked") || row.flag("premium_only")) return@mapNotNull null
            val link = row.number("id") ?: return@mapNotNull null
            val body = JSONObject().put("t", "channel").put("cid", channel).put("k", "watch").put("lid", link)
            request("/v3/resolve.php", body).optJSONObject("data")?.stream(row)
        }.distinctBy { it.url to it.headers }
    }
}
