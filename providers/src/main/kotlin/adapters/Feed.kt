package adapters

import app.anashot.api.*
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.text(key: String) =
    if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }
internal fun JSONObject.flag(key: String) = text(key)?.lowercase() in listOf("true", "1")
internal fun JSONObject.number(key: String) = text(key)?.toLongOrNull()?.takeIf { it > 0 }
internal fun JSONObject.time(key: String) = number(key)?.let { if (it < 10_000_000_000L) it * 1000 else it }
internal fun JSONArray.rows() = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject.team(key: String, score: String): Team? {
    val obj = optJSONObject(key) ?: return null
    return Team(obj.text("name") ?: return null, obj.text("logo"), optInt(score, -1).takeIf { it >= 0 })
}

internal fun JSONObject.event(ref: String, home: Team?, away: Team?, league: String?, window: WindowUtc,
                              now: Long = System.currentTimeMillis()): Match? {
    val start = time("start_time")
    val end = time("end_time")
    if (home == null || away == null || (end != null && end <= now)) return null
    val status = when (text("status")?.lowercase()) {
        "finished", "ft", "postponed", "cancelled" -> return null
        "live", "playing" -> Status.LIVE
        "break", "ht" -> Status.BREAK
        "scheduled", "upcoming" -> Status.SCHEDULED
        else -> when {
            start != null && start > now -> Status.SCHEDULED
            start != null && end != null && now in start until end -> Status.LIVE
            else -> return null
        }
    }
    if (start != null && (start >= window.end || (start < window.start && status == Status.SCHEDULED))) return null
    return Match(ref, home, away, league, start, end, status, optInt("minute", -1).takeIf { it >= 0 }, text("fixture_id"))
}

internal fun JSONObject.stream(meta: JSONObject = this): Stream? {
    if (flag("locked") || flag("premium_only") || meta.flag("locked") || meta.flag("premium_only")) return null
    val url = text("url") ?: return null
    if (!url.startsWith("https://") && !url.startsWith("http://127.0.0.1:18731/")) return null
    val format = when ((text("format") ?: url.substringBefore('?').substringAfterLast('.')).lowercase()) {
        "hls", "m3u8" -> Format.HLS
        "dash", "mpd" -> Format.DASH
        else -> return null
    }
    val headers = mutableMapOf<String, String>()
    optJSONObject("headers")?.let { obj ->
        for (name in obj.keys()) (obj.opt(name) as? String)?.let { headers[name] = it }
    }
    fun fallback(name: String, value: String?) {
        if (value != null && headers.keys.none { it.equals(name, true) }) headers[name] = value
    }
    fallback("Referer", meta.text("referer") ?: meta.text("referrer"))
    fallback("User-Agent", meta.text("user_agent"))
    return Stream(url, format, meta.text("quality") ?: meta.text("name"), meta.text("commentary"),
        headers, time("expires"))
}

abstract class Feed(final override val id: String, private val base: String) : ChannelProvider, ConfigurableFeed {
    final override val configured get() = base.isNotBlank()
    final override val version = 1
    override fun selfTest() {
        if (!configured) return
        val address = URL(base)
        check(address.userInfo == null && (address.protocol == "https" || base == "http://127.0.0.1:18731/$id"))
    }

    protected fun request(path: String, body: JSONObject? = null): JSONObject {
        check(configured)
        return getJson(base + path, body)
    }
}

internal fun getJson(location: String, body: JSONObject? = null): JSONObject {
    val connection = URL(location).openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 3000
        connection.readTimeout = 5500
        connection.setRequestProperty("Accept", "application/json")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        check(connection.responseCode == 200)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        connection.inputStream.use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(out.size() + count <= 2_097_152)
                out.write(buffer, 0, count)
            }
        }
        return JSONObject(out.toString("UTF-8"))
    } finally {
        connection.disconnect()
    }
}
