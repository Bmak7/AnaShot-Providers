package adapters

import app.anashot.api.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

internal fun JSONObject.text(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val raw = optString(key).trim()
    return raw.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
}

internal fun JSONObject.flag(key: String): Boolean {
    if (!has(key) || isNull(key)) return false
    return optString(key).trim().lowercase(Locale.ROOT) in setOf("true", "1")
}

internal fun JSONObject.number(key: String): Long? = text(key)?.toLongOrNull()?.takeIf { it > 0 }

internal fun JSONObject.idString(key: String): String? = text(key)?.takeIf { it.isNotBlank() }

internal fun JSONObject.time(key: String): Long? =
    number(key)?.let { if (it < 10_000_000_000L) it * 1000 else it }

internal fun JSONArray.rows(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject.team(
    key: String,
    scoreKey: String,
    includeScore: Boolean = true,
    imageResolver: (String?) -> String? = { it }
): Team? {
    val obj = optJSONObject(key) ?: return null
    val name = obj.text("name") ?: return null
    val badge = imageResolver(obj.text("logo"))?.takeIf { it.isNotBlank() }
    val goals = if (includeScore) optInt(scoreKey, -1).takeIf { it >= 0 } else null
    return Team(name = name, badgeUrl = badge, goals = goals)
}

internal fun JSONObject.parseStatus(start: Long?, end: Long?, now: Long): Status? {
    return when (text("status")?.lowercase(Locale.ROOT)) {
        "finished", "ft", "aet", "pen", "postponed", "cancelled", "canceled", "pst", "canc", "abd" -> null
        "live", "playing", "1h", "2h", "et", "in", "in_progress" -> Status.LIVE
        "break", "ht", "bt" -> Status.BREAK
        "scheduled", "upcoming", "ns", "tbd", "not_started" -> Status.SCHEDULED
        else -> when {
            start != null && start > now -> Status.SCHEDULED
            start != null && end != null && now in start until end -> Status.LIVE
            start != null && end == null && now in start until (start + 150 * 60_000L) -> Status.LIVE
            else -> null
        }
    }
}

internal fun JSONObject.event(
    ref: String,
    homeKey: String,
    awayKey: String,
    league: String?,
    window: WindowUtc,
    now: Long = System.currentTimeMillis(),
    channel: String? = null,
    commentary: String? = null,
    leagueLogoUrl: String? = null,
    hasStream: Boolean = true,
    imageResolver: (String?) -> String? = { it }
): Match? {
    val start = time("start_time") ?: time("kickoff_ts")
    val end = time("end_time")
    if (end != null && end <= now) return null
    val status = parseStatus(start, end, now) ?: return null
    if (start != null && (start >= window.end || (start < window.start && status == Status.SCHEDULED))) {
        return null
    }
    val includeScores = status == Status.LIVE || status == Status.BREAK
    val home = team(homeKey, "home_goals", includeScores, imageResolver) ?: return null
    val away = team(awayKey, "away_goals", includeScores, imageResolver) ?: return null
    val minute = optInt("minute", -1).takeIf { it >= 0 }
        ?: optInt("elapsed", -1).takeIf { it >= 0 }
    return Match(
        eventRef = ref,
        home = home,
        away = away,
        competition = league,
        kickoffUtc = start,
        endUtc = end,
        status = status,
        minute = minute,
        fixtureId = text("fixture_id"),
        channel = channel,
        commentary = commentary,
        leagueLogoUrl = leagueLogoUrl?.takeIf { it.isNotBlank() },
        hasStream = hasStream
    )
}

internal fun JSONObject.event(
    ref: String,
    home: Team?,
    away: Team?,
    league: String?,
    window: WindowUtc,
    now: Long = System.currentTimeMillis(),
    channel: String? = null,
    commentary: String? = null,
    leagueLogoUrl: String? = null,
    hasStream: Boolean = true
): Match? {
    val start = time("start_time") ?: time("kickoff_ts")
    val end = time("end_time")
    if (home == null || away == null || (end != null && end <= now)) return null
    val status = parseStatus(start, end, now) ?: return null
    if (start != null && (start >= window.end || (start < window.start && status == Status.SCHEDULED))) {
        return null
    }
    val includeScores = status == Status.LIVE || status == Status.BREAK
    val cleanedHome = if (includeScores) home else home.copy(goals = null)
    val cleanedAway = if (includeScores) away else away.copy(goals = null)
    val minute = optInt("minute", -1).takeIf { it >= 0 }
        ?: optInt("elapsed", -1).takeIf { it >= 0 }
    return Match(
        eventRef = ref,
        home = cleanedHome,
        away = cleanedAway,
        competition = league,
        kickoffUtc = start,
        endUtc = end,
        status = status,
        minute = minute,
        fixtureId = text("fixture_id"),
        channel = channel,
        commentary = commentary,
        leagueLogoUrl = leagueLogoUrl?.takeIf { it.isNotBlank() },
        hasStream = hasStream
    )
}

internal fun isAllowedStreamUrl(url: String): Boolean {
    val parsed = url.toHttpUrlOrNull() ?: return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
    return parsed.scheme.equals("https", true) || parsed.scheme.equals("http", true)
}

internal fun detectStreamFormat(formatHint: String?, url: String, isHlsFlag: Boolean = false): Format {
    val path = url.substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
    val hint = formatHint?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when {
        isHlsFlag || hint in setOf("hls", "m3u8") || path.endsWith(".m3u8") || path.endsWith(".css") -> Format.HLS
        hint in setOf("dash", "mpd") || path.endsWith(".mpd") -> Format.DASH
        hint in setOf("mp4", "mkv", "webm", "direct") ||
            path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mkv") -> {
            if (isHlsFlag) Format.HLS else if (hint == "direct") Format.AUTO else Format.MP4
        }
        url.contains("m3u8", ignoreCase = true) -> Format.HLS
        url.contains("mpd", ignoreCase = true) -> Format.DASH
        else -> Format.AUTO
    }
}

internal fun JSONObject.stream(meta: JSONObject = this, defaultUserAgent: String? = null): Stream? {
    if (flag("locked") || flag("premium_only") || meta.flag("locked") || meta.flag("premium_only")) return null
    val rawUrl = text("url")?.replace("www.elahmad.coo", "www.elahmad.com") ?: return null
    if (!isAllowedStreamUrl(rawUrl)) return null
    val format = detectStreamFormat(text("format"), rawUrl, optInt("is_hls", 0) == 1 || meta.optInt("is_hls", 0) == 1)
    val headers = linkedMapOf<String, String>()
    optJSONObject("headers")?.let { obj ->
        for (name in obj.keys()) {
            if (!obj.isNull(name)) {
                val value = obj.opt(name)?.toString()?.trim()
                if (!value.isNullOrBlank()) headers[name] = value
            }
        }
    }
    fun fallback(name: String, value: String?) {
        if (!value.isNullOrBlank() && headers.keys.none { it.equals(name, true) }) headers[name] = value
    }
    fallback("Referer", meta.text("referer") ?: meta.text("referrer"))
    fallback("User-Agent", meta.text("user_agent") ?: defaultUserAgent)
    // Only treat "expires" as an absolute Unix timestamp if it is >= year 2001 (prevents TTL seconds like 3600 from looking expired).
    val expiresUtc = time("expires")?.takeIf { it >= 1_000_000_000_000L }
    return Stream(
        url = rawUrl,
        format = format,
        quality = meta.text("quality") ?: meta.text("name"),
        commentary = meta.text("commentary"),
        headers = headers,
        expiresUtc = expiresUtc
    )
}

/** Pure-Kotlin RFC 4648 Base64 codec (works on JVM and Android API 24+, unlike java.util.Base64). */
internal object Base64Compat {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val DECODE = IntArray(256) { -1 }.apply {
        for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
        this['-'.code] = 62
        this['_'.code] = 63
    }

    fun encode(data: ByteArray, urlSafeNoPad: Boolean = false): String {
        val alpha = if (urlSafeNoPad) URL_ALPHABET else ALPHABET
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i++].toInt() and 0xFF
            val hasB1 = i < data.size
            val b1 = if (hasB1) data[i++].toInt() and 0xFF else 0
            val hasB2 = i < data.size
            val b2 = if (hasB2) data[i++].toInt() and 0xFF else 0
            out.append(alpha[b0 ushr 2])
            out.append(alpha[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) out.append(alpha[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            else if (!urlSafeNoPad) out.append('=')
            if (hasB2) out.append(alpha[b2 and 0x3F])
            else if (!urlSafeNoPad) out.append('=')
        }
        return out.toString()
    }

    fun decode(input: String): ByteArray {
        val out = ByteArrayOutputStream((input.length * 3) / 4 + 3)
        var acc = 0
        var bits = 0
        for (ch in input) {
            if (ch == '=' || ch.isWhitespace()) continue
            val code = if (ch.code < 256) DECODE[ch.code] else -1
            require(code >= 0) { "Invalid Base64 character" }
            acc = (acc shl 6) or code
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

internal fun isValidEndpointOverride(httpsBase: String): Boolean {
    if (httpsBase.isBlank()) return true
    val parsed = httpsBase.toHttpUrlOrNull() ?: return false
    return parsed.username.isEmpty() && parsed.password.isEmpty() &&
        (parsed.isHttps || (parsed.host == "127.0.0.1" && parsed.port == 18731))
}
