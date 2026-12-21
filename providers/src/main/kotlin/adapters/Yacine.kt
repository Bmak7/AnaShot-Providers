package adapters

import app.anashot.api.*
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class Yacine private constructor(
    private val overrideBase: String,
    private val api: YacineApi
) : ChannelProvider, ConfigurableFeed {

    constructor() : this(yacineBase)
    constructor(base: String = yacineBase) : this(base.trimEnd('/'), YacineApi(overrideBase = base.trimEnd('/').ifBlank { null }))
    internal constructor(api: YacineApi) : this("", api)

    override val id: String = "yacine"
    override val version: Int = 2
    override val configured: Boolean = true

    override fun withEndpoint(httpsBase: String): MatchProvider {
        val cleaned = httpsBase.trim().trimEnd('/')
        return Yacine(cleaned, YacineApi(overrideBase = cleaned.ifBlank { null }))
    }

    override fun selfTest() {
        check(isValidEndpointOverride(overrideBase)) { "Invalid YacineTV endpoint override" }
        val sample = """{"data":[]}"""
        check(api.decodeResponse(sample, "123")?.optJSONArray("data") != null)
    }

    override fun listMatches(windowUtc: WindowUtc): List<Match> {
        val root = api.get("/events") ?: throw IllegalStateException("YacineTV events unavailable")
        return parse(root, windowUtc)
    }

    internal fun parse(root: JSONObject, window: WindowUtc, now: Long = System.currentTimeMillis()): List<Match> =
        root.optJSONArray("data")?.rows().orEmpty().mapNotNull { row ->
            if (row.flag("is_hide")) return@mapNotNull null
            val ref = row.idString("id") ?: return@mapNotNull null
            row.event(
                ref = "event:$ref",
                homeKey = "team_1",
                awayKey = "team_2",
                league = row.text("champions"),
                window = window,
                now = now,
                channel = row.text("channel"),
                commentary = row.text("commentary"),
                hasStream = true
            )
        }

    override fun listChannels(): List<Channel> {
        val categoriesRoot = api.get("/categories") ?: throw IllegalStateException("YacineTV categories unavailable")
        val topCategories = categoriesRoot.optJSONArray("data")?.rows().orEmpty()
        if (topCategories.isEmpty()) return emptyList()

        val seen = Collections.synchronizedSet(mutableSetOf<String>())
        val pool = Executors.newFixedThreadPool(4)
        try {
            fun visit(row: JSONObject, depth: Int): List<Channel> {
                val catId = row.idString("id") ?: return emptyList()
                if (depth >= 5 || row.flag("is_hide") || !seen.add(catId)) return emptyList()
                val childCount = row.optInt("child_count", 0)
                if (childCount > 0) {
                    val children = api.get("/categories/$catId")?.optJSONArray("data")?.rows().orEmpty()
                    if (children.isNotEmpty()) {
                        return children.flatMap { visit(it, depth + 1) }
                    }
                }
                val channelsRoot = api.get("/categories/$catId/channels") ?: return emptyList()
                return channels(channelsRoot, row.text("name"))
            }

            val tasks = topCategories.map { row -> Callable { visit(row, 0) } }
            return pool.invokeAll(tasks)
                .flatMap { runCatching { it.get() }.getOrDefault(emptyList()) }
                .distinctBy { it.ref }
        } finally {
            pool.shutdownNow()
        }
    }

    internal fun channels(root: JSONObject, category: String?): List<Channel> =
        root.optJSONArray("data")?.rows().orEmpty().mapNotNull { row ->
            if (row.flag("is_hide") || row.flag("locked") || row.flag("premium_only")) return@mapNotNull null
            val id = row.idString("id") ?: return@mapNotNull null
            val name = row.text("title") ?: row.text("name") ?: return@mapNotNull null
            val logo = row.text("logo") ?: row.text("image")
            Channel(ref = "channel:$id", name = name, group = category, logoUrl = logo)
        }

    override fun resolve(eventRef: String): List<Stream> {
        val path = when {
            eventRef.startsWith("channel:") -> "/channel/${eventRef.substringAfter(':')}"
            eventRef.startsWith("event:") -> "/event/${eventRef.substringAfter(':')}"
            else -> "/event/$eventRef"
        }
        val root = api.get(path) ?: return emptyList()
        val array = root.optJSONArray("data") ?: root.optJSONArray("links") ?: return emptyList()
        return array.rows()
            .mapNotNull { it.stream(defaultUserAgent = YacineApi.API_USER_AGENT) }
            .distinctBy { it.url to it.headers }
    }
}
