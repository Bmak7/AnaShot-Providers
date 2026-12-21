package adapters

import app.anashot.api.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class Oscar private constructor(
    private val overrideBase: String,
    private val api: OscarApi,
    private val streamResolverClient: OkHttpClient
) : ChannelProvider, ConfigurableFeed, StatefulProvider {

    constructor() : this(oscarBase)
    constructor(base: String = oscarBase) : this(
        base.trimEnd('/'),
        OscarApi(overrideBase = base.trimEnd('/').ifBlank { null }),
        OkHttpClient()
    )
    internal constructor(api: OscarApi) : this("", api, OkHttpClient())

    private var storageDir: File? = null

    override val id: String = "oscar"
    override val version: Int = 2
    override val configured: Boolean = true

    override fun initStorage(directory: File) {
        storageDir = directory
        api.attachStorage(directory)
    }

    override fun withEndpoint(httpsBase: String): MatchProvider {
        val cleaned = httpsBase.trim().trimEnd('/')
        return Oscar(cleaned, OscarApi(overrideBase = cleaned.ifBlank { null }), streamResolverClient).also {
            storageDir?.let(it::initStorage)
        }
    }

    override fun selfTest() {
        check(isValidEndpointOverride(overrideBase)) { "Invalid OS TV endpoint override" }
        val cfg = OscarApi.decodeConfiguration(
            """{"default_domain":"https://api.example.org","backup_domains":[]}"""
        )
        check(cfg.domains.contains("https://api.example.org"))
    }

    private fun channelRows(): List<JSONObject> {
        val firstRaw = api.get("/channels/?page=1&limit=200") ?: return emptyList()
        val firstRoot = JSONObject(firstRaw)
        val out = firstRoot.optJSONArray("data")?.rows().orEmpty().toMutableList()
        val totalPages = firstRoot.optJSONObject("pagination")?.optInt("total_pages", 1)?.coerceIn(1, 10) ?: 1
        if (totalPages > 1) {
            val pool = Executors.newFixedThreadPool((totalPages - 1).coerceAtMost(4))
            try {
                val pages = (2..totalPages).map { page ->
                    pool.submit(Callable {
                        val raw = api.get("/channels/?page=$page&limit=200") ?: return@Callable emptyList<JSONObject>()
                        JSONObject(raw).optJSONArray("data")?.rows().orEmpty()
                    })
                }
                pages.forEach { future ->
                    out.addAll(runCatching { future.get() }.getOrDefault(emptyList()))
                }
            } finally {
                pool.shutdownNow()
            }
        }
        return out.filterNot { it.flag("locked") || it.flag("premium_only") || it.flag("is_hide") }
    }

    override fun listChannels(): List<Channel> = channelRows().mapNotNull { row ->
        val id = row.idString("id") ?: return@mapNotNull null
        val name = row.text("name") ?: return@mapNotNull null
        if (row.has("streams_count") && row.optInt("streams_count", -1) == 0) return@mapNotNull null
        val group = row.text("category_label") ?: row.text("category_name") ?: row.text("category")
            ?: row.text("country_name")
        val logo = api.imageUrl(row.text("logo")).ifBlank { api.imageUrl(row.text("cover")) }
            .takeIf { it.isNotBlank() }
        Channel(ref = "channel:$id", name = name, group = group, logoUrl = logo)
    }.distinctBy { it.ref }

    override fun listMatches(windowUtc: WindowUtc): List<Match> {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val homeFuture = pool.submit(Callable { api.get("/v2/home.php?app_version=18") })
            val channelsFuture = pool.submit(Callable { channelRows() })
            val homeRaw = homeFuture.get() ?: throw IllegalStateException("OS TV home unavailable")
            val channels = channelsFuture.get()
            val sections = JSONObject(homeRaw).getJSONObject("data")
                .optJSONArray("sections")?.rows().orEmpty()
                .filter { it.text("section_type") == "today_matches" }
                .flatMap { it.optJSONArray("items")?.rows().orEmpty() }
            if (sections.isEmpty()) return emptyList()
            return parse(sections, channels, windowUtc)
        } finally {
            pool.shutdownNow()
        }
    }

    internal fun parse(
        rows: List<JSONObject>,
        channels: List<JSONObject>,
        window: WindowUtc,
        now: Long = System.currentTimeMillis()
    ): List<Match> {
        val index = channels.groupBy { normalizeChannelName(it.text("name")) }
        return rows.mapNotNull { row ->
            val id = row.idString("id") ?: return@mapNotNull null
            val channelName = row.text("channel_name")
            val targetId = channelName?.let { name ->
                index[normalizeChannelName(name)]?.singleOrNull()?.idString("id")
            }
            val ref = if (targetId != null) "match:$id:$targetId" else "scores:$id"
            val leagueLogo = api.imageUrl(row.text("league_logo")).takeIf { it.isNotBlank() }
            row.event(
                ref = ref,
                homeKey = "home_team",
                awayKey = "away_team",
                league = row.text("league_name") ?: row.text("league"),
                window = window,
                now = now,
                channel = channelName,
                commentary = row.text("commentator") ?: row.text("commentary"),
                leagueLogoUrl = leagueLogo,
                hasStream = targetId != null,
                imageResolver = { api.imageUrl(it) }
            )
        }
    }

    override fun resolve(eventRef: String): List<Stream> {
        if (eventRef.startsWith("scores:")) return emptyList()
        val channelId = eventRef.substringAfterLast(':')
        if (channelId.isBlank() || !channelId.all(Char::isDigit)) return emptyList()
        val raw = api.get("/v3/channels/show.php?id=$channelId") ?: return emptyList()
        val rows = JSONObject(raw).optJSONObject("data")?.optJSONArray("streams")?.rows().orEmpty()
            .filterNot { it.flag("locked") || it.flag("premium_only") }
        if (rows.isEmpty()) return emptyList()

        val pool = Executors.newFixedThreadPool(rows.size.coerceIn(1, 4))
        try {
            val resolved = rows.map { row ->
                pool.submit(Callable {
                    val linkId = row.number("id")?.toInt() ?: return@Callable null
                    val data = api.resolve("channel", channelId, linkId)
                    resolvedStream(data, row)
                })
            }.mapNotNull { runCatching { it.get() }.getOrNull() }
            return resolved
                .distinctBy { it.url to it.headers }
                .sortedByDescending { qualityRank(it.quality.orEmpty()) }
        } finally {
            pool.shutdownNow()
        }
    }

    internal fun resolvedStream(data: JSONObject?, fallback: JSONObject): Stream? {
        data ?: return null
        val deepLink = data.text("deep_link").orEmpty()
        val url = deepLinkParam(deepLink, "url")
            ?: data.text("url")
            ?: return null
        if (!isAllowedStreamUrl(url) || isWarningClip(url)) return null

        val headers = linkedMapOf<String, String>()
        listOfNotNull(fallback.optJSONObject("headers"), data.optJSONObject("headers")).forEach { obj ->
            for (name in obj.keys()) {
                val value = obj.opt(name) as? String
                if (!value.isNullOrBlank()) headers[name] = value
            }
        }
        val ua = deepLinkParam(deepLink, "ua")
            ?: fallback.text("user_agent")
            ?: if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) LIVE_STREAM_UA_FALLBACK else null
        if (!ua.isNullOrBlank() && headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            headers["User-Agent"] = ua
        }
        deepLinkParam(deepLink, "cookies")?.let { headers["Cookie"] = it }
        (deepLinkParam(deepLink, "referer") ?: fallback.text("referrer"))?.let {
            if (headers.keys.none { k -> k.equals("Referer", ignoreCase = true) }) headers["Referer"] = it
        }

        val finalUrl = resolveRedirectedMp4(url, headers)
        val path = finalUrl.toHttpUrlOrNull()?.encodedPath.orEmpty()
        val isHls = data.optInt("is_hls", 0) == 1 ||
            fallback.optInt("is_hls", 0) == 1 ||
            path.endsWith(".css", ignoreCase = true) ||
            path.endsWith(".m3u8", ignoreCase = true)
        val format = detectStreamFormat(data.text("type") ?: fallback.text("format"), finalUrl, isHls)
            ?: Format.HLS
        val quality = data.text("quality") ?: fallback.text("quality") ?: "Auto"
        val server = data.text("server") ?: fallback.text("server_name")
        val label = if (!server.isNullOrBlank() && !server.contains(quality, ignoreCase = true)) {
            "$quality · $server"
        } else {
            quality
        }
        return Stream(
            url = finalUrl,
            format = format,
            quality = label,
            commentary = fallback.text("commentary"),
            headers = headers
        )
    }

    private fun isWarningClip(url: String): Boolean {
        val path = url.toHttpUrlOrNull()?.encodedPath.orEmpty()
        return path.contains("/Al-Hekaya/Al-Hekaya-S01-EP001/", ignoreCase = true) &&
            path.endsWith("/index.css", ignoreCase = true)
    }

    private fun resolveRedirectedMp4(url: String, headers: Map<String, String>): String {
        val host = url.toHttpUrlOrNull()?.host ?: return url
        if (!host.equals("cdn.seriesmp4.com", ignoreCase = true)) return url
        return runCatching {
            val req = Request.Builder().url(url).apply {
                headers.forEach { (k, v) -> header(k, v) }
            }.build()
            streamResolverClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (body.trimStart().startsWith("<")) {
                    Regex("""<iframe[^>]+src="([^"]+)"""").find(body)
                        ?.groupValues?.getOrNull(1)
                        ?.replace("&amp;", "&")
                        ?.takeIf { isAllowedStreamUrl(it) }
                        ?: url
                } else {
                    url
                }
            }
        }.getOrDefault(url)
    }

    private fun deepLinkParam(deepLink: String, name: String): String? {
        if (deepLink.isBlank()) return null
        val viaHttpUrl = runCatching {
            ("https://" + deepLink.substringAfter("://", "")).toHttpUrlOrNull()
                ?.queryParameter(name)?.takeIf { it.isNotBlank() }
        }.getOrNull()
        if (viaHttpUrl != null) return viaHttpUrl
        val query = deepLink.substringAfter('?', "")
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            if (pair.substring(0, eq) == name) {
                val raw = pair.substring(eq + 1)
                return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                    .takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun normalizeChannelName(name: String?): String =
        name.orEmpty().trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private fun qualityRank(q: String): Int =
        Regex("(\\d{3,4})").find(q)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: when {
            q.contains("4K", true) || q.contains("UHD", true) -> 2160
            q.contains("FHD", true) -> 1080
            q.contains("HD", true) -> 720
            q.contains("SD", true) -> 480
            else -> 0
        }

    companion object {
        private const val LIVE_STREAM_UA_FALLBACK = "TDMuaNEW"
    }
}
