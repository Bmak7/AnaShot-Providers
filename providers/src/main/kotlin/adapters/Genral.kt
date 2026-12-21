/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from AnaStream GenralTvSource.kt and GenralTvModels.kt,
 * revision be364833c330930ccde8bda415d830dbaf21536b.
 * Copyright (C) 2026 Bmak7 and AnaStream contributors.
 */
package adapters

import app.anashot.api.*
import adapters.GenralApi.Companion.servers
import adapters.GenralApi.Companion.value
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Match and channel capability only; films, series and downloads remain outside AnaShot. */
class Genral private constructor(private val overrideBase: String, private val api: GenralApi) :
    ChannelProvider, ConfigurableFeed, StatefulProvider {
    constructor() : this(genralBase, GenralApi(overrideBase = genralBase))
    internal constructor(api: GenralApi) : this("", api)

    private var storage: File? = null
    private val resolver = GenralResolver(api)
    override val id = "genraltv"
    override val version = 1
    override val configured = true

    override fun initStorage(directory: File) {
        storage = directory
        api.attachStorage(directory)
    }

    override fun withEndpoint(httpsBase: String): MatchProvider {
        val base = httpsBase.trim().trimEnd('/')
        require(isValidEndpointOverride(base))
        return Genral(base, GenralApi(overrideBase = base)).also { provider -> storage?.let(provider::initStorage) }
    }

    override fun selfTest() {
        check(isValidEndpointOverride(overrideBase))
        check(GenralApi.decodePage("{\"data\":[]}").rows.isEmpty())
        check(identity(JSONObject("{\"id\":\"sample\"}"), false) == "sample")
    }

    override fun listChannels(): List<Channel> {
        val groups = runCatching { catalog(CATEGORIES) }.getOrDefault(emptyList())
            .associateBy { it.value("key") }
        return catalog(CHANNELS).filter { eligible(it) }.mapNotNull { row ->
            val ref = identity(row, false).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = row.text("title") ?: row.text("name") ?: return@mapNotNull null
            val group = groups[row.value("key")]
            Channel("channel:$ref", name, group?.text("title") ?: row.text("key"),
                api.image(row.text("logo") ?: group?.text("logo")))
        }.distinctBy { it.ref }.take(2000)
    }

    override fun listMatches(windowUtc: WindowUtc): List<Match> =
        parse(catalog(MATCHES), windowUtc, System.currentTimeMillis())

    internal fun parse(rows: List<JSONObject>, window: WindowUtc, now: Long): List<Match> =
        rows.filter { eligible(it) }.mapNotNull { row ->
            val ref = identity(row, true).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val home = row.text("ft_name") ?: row.text("team1") ?: return@mapNotNull null
            val away = row.text("st_name") ?: row.text("team2") ?: return@mapNotNull null
            val start = row.time("start_time") ?: parseClock(row.text("time") ?: row.text("match_time"), window.start)
            val end = row.time("end_time")
            if (end != null && end <= now) return@mapNotNull null
            val explicit = row.value("status").lowercase(Locale.ROOT)
            // A past kickoff alone cannot establish a live broadcast or score.
            val status = when (explicit) {
                "finished", "ft", "aet", "pen", "postponed", "cancelled", "canceled", "pst", "canc", "abd" -> return@mapNotNull null
                "live", "playing", "1h", "2h", "et", "in", "in_progress" -> Status.LIVE
                "break", "ht", "bt" -> Status.BREAK
                "scheduled", "upcoming", "ns", "tbd", "not_started" -> Status.SCHEDULED
                else -> when {
                    start != null && start > now -> Status.SCHEDULED
                    start != null && end != null && now in start until end -> Status.LIVE
                    else -> Status.SCHEDULED
                }
            }
            if (start != null && (start >= window.end ||
                    (status == Status.SCHEDULED && start < window.start) ||
                    start < window.start - 86_400_000L)) return@mapNotNull null
            val scores = status == Status.LIVE || status == Status.BREAK
            fun goals(key: String) = if (scores) row.optInt(key, -1).takeIf { it >= 0 } else null
            Match(
                eventRef = "match:$ref",
                home = Team(home, api.image(row.text("ft_logo") ?: row.text("img1")), goals("home_goals")),
                away = Team(away, api.image(row.text("st_logo") ?: row.text("img2")), goals("away_goals")),
                competition = row.text("champion") ?: row.text("champions") ?: row.text("league"),
                kickoffUtc = start,
                endUtc = end,
                status = status,
                minute = if (scores) row.optInt("minute", -1).takeIf { it >= 0 }
                    ?: row.optInt("elapsed", -1).takeIf { it >= 0 } else null,
                fixtureId = row.text("fixture_id"),
                channel = row.text("channel") ?: row.text("channels"),
                commentary = row.text("commentator") ?: row.text("commenter") ?: row.text("commentary")
                    ?: row.text("voice") ?: row.text("mic"),
                leagueLogoUrl = api.image(row.text("league_logo")),
                hasStream = row.servers().any(resolver::supported)
            )
        }.distinctBy { it.eventRef }.take(500)

    override fun resolve(eventRef: String): List<Stream> {
        val kind = eventRef.substringBefore(':')
        val ref = eventRef.substringAfter(':', "")
        if (kind !in setOf("channel", "match") || !REF.matches(ref)) return emptyList()
        val row = catalog(if (kind == "match") MATCHES else CHANNELS, fresh = true)
            .firstOrNull { eligible(it) && identity(it, kind == "match") == ref } ?: return emptyList()
        return resolver.resolve(row.servers())
    }

    private fun catalog(path: String, fresh: Boolean = false): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        val seen = mutableSetOf<String>()
        var next = path
        repeat(10) {
            if (next.isBlank() || !seen.add(next) || result.size >= 2000) return result.take(2000)
            val page = api.page(next, fresh)
            result += page.rows
            next = page.next
        }
        return result.take(2000)
    }

    companion object {
        internal const val CHANNELS = "/get/?from=channels&cat=channels&parent=allchannels"
        internal const val CATEGORIES = "/get/?from=categories"
        internal const val MATCHES = "/matches/"
        private val REF = Regex("[A-Za-z0-9_-]{1,128}")
        private fun eligible(row: JSONObject) = !row.flag("is_hide") && !row.flag("locked") && !row.flag("premium_only")

        internal fun identity(row: JSONObject, match: Boolean): String {
            row.text("id")?.takeIf { REF.matches(it) }?.let { return it }
            if (!match || row.has("id")) return ""
            // Metadata and scores can change without changing the provider-local reference.
            val home = row.value("ft_name").ifBlank { row.value("team1") }
            val away = row.value("st_name").ifBlank { row.value("team2") }
            if (home.isBlank() || away.isBlank()) return ""
            val key = listOf(home, away, row.value("start_time").ifBlank { row.value("time") },
                row.value("champion").ifBlank { row.value("league") }).joinToString("|")
            return GenralApi.hex(MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))).take(24)
        }

        internal fun parseClock(raw: String?, day: Long): Long? {
            if (raw.isNullOrBlank()) return null
            val text = raw.map { when (it) {
                in '٠'..'٩' -> '0' + (it - '٠')
                in '۰'..'۹' -> '0' + (it - '۰')
                else -> it
            } }.joinToString("").trim().uppercase(Locale.ENGLISH).replace('.', ':')
            text.toLongOrNull()?.takeIf { it > 0 }?.let { return if (it < 10_000_000_000L) it * 1000 else it }
            for (pattern in listOf("H:mm", "h:mm a", "H:mm:ss")) {
                val format = SimpleDateFormat(pattern, Locale.ENGLISH).apply { isLenient = false }
                val position = ParsePosition(0)
                val time = format.parse(text, position) ?: continue
                if (position.index != text.length) continue
                val clock = Calendar.getInstance().apply { timeInMillis = time.time }
                return Calendar.getInstance().apply {
                    timeInMillis = day
                    set(Calendar.HOUR_OF_DAY, clock.get(Calendar.HOUR_OF_DAY))
                    set(Calendar.MINUTE, clock.get(Calendar.MINUTE))
                    set(Calendar.SECOND, clock.get(Calendar.SECOND))
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
            }
            return null
        }
    }
}
