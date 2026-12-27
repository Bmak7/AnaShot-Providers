package adapters

import app.anashot.api.*
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

class Yacine private constructor(
    private val overrideBase: String,
    private val api: YacineApi
) : ChannelProvider, ConfigurableFeed, StatefulProvider {

    constructor() : this(yacineBase)
    constructor(base: String = yacineBase) : this(base.trimEnd('/'), YacineApi(overrideBase = base.trimEnd('/').ifBlank { null }))
    internal constructor(api: YacineApi) : this("", api)

    private var storageDir: File? = null

    @Volatile
    private var cachedChannels: List<Channel> = emptyList()
    @Volatile
    private var channelsLoadedAt: Long = 0L
    @Volatile
    private var verifiedCatalogBase: String? = null
    @Volatile
    private var catalogVerifiedAt: Long = 0L

    override val id: String = "yacine"
    override val version: Int = 10
    override val configured: Boolean = true

    override fun initStorage(directory: File) {
        storageDir = directory
        api.attachStorage(directory)
    }

    override fun withEndpoint(httpsBase: String): MatchProvider {
        val cleaned = httpsBase.trim().trimEnd('/')
        return Yacine(cleaned, YacineApi(overrideBase = cleaned.ifBlank { null })).also {
            storageDir?.let(it::initStorage)
        }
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

    override fun listChannels(): List<Channel> = loadChannels(verifyHandshake = true)

    private fun loadChannels(verifyHandshake: Boolean): List<Channel> {
        val now = System.currentTimeMillis()
        if (verifyHandshake && cachedChannels.isNotEmpty() && now - channelsLoadedAt < CHANNEL_CACHE_TTL_MS) {
            return cachedChannels
        }
        var result = fetchChannelsFromCurrentCatalog()
        if (verifyHandshake && overrideBase.isBlank() && result.isNotEmpty()) {
            val base = api.activeBaseUrl
            val recentlyVerified = base == verifiedCatalogBase && now - catalogVerifiedAt < CATALOG_VERIFY_TTL_MS
            if (!recentlyVerified) {
                val sampleId = result.firstNotNullOfOrNull { it.ref.removePrefix("channel:").takeIf { id -> id.isNotBlank() } }
                if (sampleId != null) {
                    if (api.probeChannelPlayable(sampleId)) {
                        verifiedCatalogBase = base
                        catalogVerifiedAt = System.currentTimeMillis()
                    } else if (api.lastPlaybackSaw404) {
                        // The live playback server is reachable but rejected this catalog host's channel ID
                        // with 404 -> stale/mismatched catalog host (e.g. cached worker). Quarantine & self-heal.
                        api.demoteCatalogBase(base)
                        api.invalidateRouting()
                        val healed = runCatching { fetchChannelsFromCurrentCatalog() }.getOrDefault(emptyList())
                        if (healed.isNotEmpty()) {
                            result = healed
                            val healedSample = healed.first().ref.removePrefix("channel:")
                            if (api.probeChannelPlayable(healedSample)) {
                                verifiedCatalogBase = api.activeBaseUrl
                                catalogVerifiedAt = System.currentTimeMillis()
                            }
                        }
                    }
                }
            }
        }
        if (result.isNotEmpty()) {
            cachedChannels = result
            channelsLoadedAt = System.currentTimeMillis()
        }
        return result
    }

    private fun fetchChannelsFromCurrentCatalog(): List<Channel> {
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
            return topFutures
                .flatMap { runCatching { it.join() }.getOrDefault(emptyList()) }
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
        val direct = resolveOnce(eventRef)
        if (direct.isNotEmpty()) return direct

        // On-tap self-healing: if a channel ID returned 404 (mid-session ID rotation or stale catalog),
        // first refresh from the active catalog host (in case it already rotated IDs), and if the ID is
        // still stale or unplayable, demote that catalog host and refresh from the next healthy host.
        if (overrideBase.isBlank() && eventRef.startsWith("channel:") && api.lastPlaybackSaw404) {
            val previous = cachedChannels.firstOrNull { it.ref == eventRef }
            if (previous != null) {
                verifiedCatalogBase = null
                channelsLoadedAt = 0L
                val firstRefresh = runCatching { loadChannels(verifyHandshake = false) }.getOrDefault(emptyList())
                val firstMatch = findMatchingChannel(firstRefresh, previous)
                if (firstMatch != null && firstMatch.ref != eventRef) {
                    val healed = resolveOnce(firstMatch.ref)
                    if (healed.isNotEmpty()) return healed
                }
                api.demoteCatalogBase(api.activeBaseUrl)
                api.invalidateRouting()
                channelsLoadedAt = 0L
                val secondRefresh = runCatching { loadChannels(verifyHandshake = false) }.getOrDefault(emptyList())
                val secondMatch = findMatchingChannel(secondRefresh, previous)
                if (secondMatch != null && secondMatch.ref != eventRef) {
                    return resolveOnce(secondMatch.ref)
                }
            }
        }
        return emptyList()
    }

    private fun resolveOnce(eventRef: String): List<Stream> {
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

    private fun findMatchingChannel(candidates: List<Channel>, target: Channel): Channel? {
        val targetName = normalizeLabel(target.name)
        val targetGroup = normalizeLabel(target.group)
        return candidates.firstOrNull {
            normalizeLabel(it.name) == targetName && normalizeLabel(it.group) == targetGroup
        } ?: candidates.firstOrNull {
            normalizeLabel(it.name) == targetName
        }
    }

    private fun normalizeLabel(value: String?): String =
        value?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("\\s+"), " ").orEmpty()

    companion object {
        private const val CHANNEL_CACHE_TTL_MS = 45_000L
        private const val CATALOG_VERIFY_TTL_MS = 10 * 60_000L
    }
}
