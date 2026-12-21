package adapters

import app.anashot.api.*
import org.json.JSONObject

class Yacine(base: String = yacineBase) : Feed("yacine", base) {
    override fun withEndpoint(httpsBase: String) = Yacine(httpsBase)

    override fun listChannels(): List<Channel> {
        val categories = request("/categories").getJSONArray("data").rows()
        val seen = mutableSetOf<Long>()
        fun visit(row: JSONObject, depth: Int): List<Channel> {
            val id = row.number("id") ?: return emptyList()
            if (depth >= 5 || seen.size >= 48 || row.flag("is_hide") || !seen.add(id)) return emptyList()
            if (row.number("child_count") != null) {
                val children = request("/categories/$id").getJSONArray("data").rows()
                if (children.isNotEmpty()) return children.flatMap { visit(it, depth + 1) }
            }
            return channels(request("/categories/$id/channels"), row.text("name"))
        }
        return categories.flatMap { visit(it, 0) }.distinctBy { it.ref }
    }

    internal fun channels(root: JSONObject, category: String?) =
        root.getJSONArray("data").rows().mapNotNull { row ->
            if (row.flag("is_hide") || row.flag("locked") || row.flag("premium_only")) return@mapNotNull null
            val id = row.number("id") ?: return@mapNotNull null
            val name = row.text("title") ?: row.text("name") ?: return@mapNotNull null
            Channel("channel:$id", name, category)
        }

    override fun listMatches(windowUtc: WindowUtc) = parse(request("/events"), windowUtc)

    internal fun parse(root: JSONObject, window: WindowUtc) =
        root.getJSONArray("data").rows().mapNotNull { row ->
            if (row.flag("is_hide")) return@mapNotNull null
            val ref = row.number("id") ?: return@mapNotNull null
            row.event(ref.toString(), row.team("team_1", "home_goals"), row.team("team_2", "away_goals"),
                row.text("champions"), window)
        }

    override fun resolve(eventRef: String): List<Stream> {
        val root = if (eventRef.startsWith("channel:")) {
            request("/channel/${eventRef.substringAfter(':').toLong()}")
        } else request("/event/${eventRef.toLong()}")
        return (root.optJSONArray("data") ?: root.getJSONArray("links")).rows()
            .mapNotNull { it.stream() }.distinctBy { it.url to it.headers }
    }
}
