package adapters

import app.anashot.api.*
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

class Yacine private constructor(
    private val overrideBase: String,
    private val api: YacineApi
) : ChannelProvider, ConfigurableFeed {

    constructor() : this(yacineBase)
    constructor(base: String = yacineBase) : this(base.trimEnd('/'), YacineApi(overrideBase = base.trimEnd('/').ifBlank { null }))
    internal constructor(api: YacineApi) : this("", api)

    @Volatile
    private var cachedChannels: List<Channel> = emptyList()
    @Volatile
    private var channelsLoadedAt: Long = 0L

    override val id: String = "yacine"
    override val version: Int = 3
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
        val now = System.currentTimeMillis()
        if (cachedChannels.isNotEmpty() && now - channelsLoadedAt < CHANNEL_CACHE_TTL_MS) {
            return cachedChannels
        }
        val categoriesRoot = api.get("/categories") ?: throw IllegalStateException("YacineTV categories unavailable")
        val topCategories = categoriesRoot.optJSONArray("data")?.rows().orEmpty()
        if (topCategories.isEmpty()) return emptyList()

        val seen = Collections.synchronizedSet(mutableSetOf<String>())
        val pool = Executors.newCachedThreadPool()
        try {
            fun visit(row: JSONObject, depth: Int): List<Channel> {
                val catId = row.idString("id") ?: return emptyList()
                if (depth >= 5 || row.flag("is_hide") || !seen.add(catId)) return emptyList()
                val childCount = row.optInt("child_count", 0)
                if (childCount == 0) {
                    val channelsRoot = api.get("/categories/$catId/channels")
                    val direct = channelsRoot?.let { channels(it, row.text("name")) }.orEmpty()
                    if (direct.isNotEmpty()) return direct
                }
                val children = api.get("/categories/$catId")?.optJSONArray("data")?.rows().orEmpty()
                if (children.isNotEmpty()) {
                    val nestedFutures = children.map { child ->
                        CompletableFuture.supplyAsync({ visit(child, depth + 1) }, pool)
                    }
                    val nested = nestedFutures.flatMap { runCatching { it.join() }.getOrDefault(emptyList()) }
                    if (nested.isNotEmpty() || childCount == 0) return nested
                }
                val channelsRoot = api.get("/categories/$catId/channels") ?: return emptyList()
                return channels(channelsRoot, row.text("name"))
            }

            val topFutures = topCategories.map { row ->
                CompletableFuture.supplyAsync({ visit(row, 0) }, pool)
            }
            val result = topFutures
                .flatMap { runCatching { it.join() }.getOrDefault(emptyList()) }
                .distinctBy { it.ref }
            if (result.isNotEmpty()) {
                cachedChannels = result
                channelsLoadedAt = System.currentTimeMillis()
            }
            return result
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

    companion object {
        private const val CHANNEL_CACHE_TTL_MS = 45_000L
    }
}
