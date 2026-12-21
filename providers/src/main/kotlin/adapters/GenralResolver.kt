/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from AnaStream GenralTvResolver.kt, revision be364833c330930ccde8bda415d830dbaf21536b.
 * Copyright (C) 2026 Bmak7 and AnaStream contributors.
 */
package adapters

import adapters.GenralApi.Companion.servers
import adapters.GenralApi.Companion.value
import app.anashot.api.Format
import app.anashot.api.Stream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Uses the existing catalog protocol. Unsupported host capabilities never become playable URLs. */
internal class GenralResolver(private val api: GenralApi) {
    fun supported(row: JSONObject): Boolean = row.value("scheme").isBlank() &&
        !row.flag("locked") && !row.flag("premium_only") && row.value("url").isNotBlank() &&
        headers(row).let { "use-replace" !in it && "edge-api-url" !in it }

    fun resolve(rows: List<JSONObject>): List<Stream> {
        val supported = rows.filter(::supported).distinctBy { it.toString() }.take(32)
        if (supported.isEmpty()) return emptyList()
        val settings = api.settings()
        val pool = Executors.newFixedThreadPool(minOf(4, supported.size))
        return try {
            pool.invokeAll(supported.map { row -> Callable {
                runCatching { server(row, settings, 0) }.getOrDefault(emptyList())
            } }, 13, TimeUnit.SECONDS)
                .flatMap { runCatching { it.get() }.getOrDefault(emptyList()) }
                .distinctBy { it.url to it.headers }
                .take(32)
        } finally { pool.shutdownNow() }
    }

    private fun server(row: JSONObject, settings: JSONObject, depth: Int): List<Stream> {
        if (depth > 3 || !supported(row)) return emptyList()
        val raw = row.value("url")
        val label = row.text("name") ?: row.text("quality") ?: "GENRAL TV"
        val flags = headers(row)
        flags.putIfAbsent("User-Agent", settings.value("user_agent").ifBlank { "okhttp/5.1.0" })
        val find = flags.remove("find").orEmpty()
        val web = flags.remove("web") == "y"
        flags.remove("use-jwp")
        flags.remove("use-p2p")
        val useToken = flags.remove("use-token") != null
        val multi = flags.remove("use-multi-hosts") != null
        val yc = flags.remove("use-yc") != null || raw.contains("variety-buy.store")
        val ycKey = flags.remove("yc-key") ?: "c!xZj+N9&G@Ev@vw"
        val legacy = flags.remove("use-tk") != null
        val customKey = flags.remove("key")
        val customId = flags.remove("id")
        val streamKey = flags.remove("streamKey") ?: settings.value("stream_key")
        if (useToken) flags["x-aghmourdev-token"] = playerToken()
        val urls = when {
            raw.startsWith("stream=") && multi -> multiUrls(raw.removePrefix("stream="), api.address(), streamKey,
                settings.value("stream_hosts"))
            customKey != null && customId != null -> listOf(signedUrl(raw, customId, api.address(), customKey))
            raw.startsWith("id=") -> listOf(signedUrl(settings.value("remote_url"), raw.removePrefix("id="),
                api.address(), settings.value("remote_key")))
            raw.startsWith("stream=") || legacy -> {
                val base = settings.value("remote_url_2")
                if (base.isBlank()) emptyList() else listOf(base + raw.removePrefix("stream=") + "?token=" +
                    digest("MD5", api.address() + ":" + settings.value("remote_key_2")))
            }
            else -> listOf(api.absolute(raw))
        }
        // These catalog flags describe wrappers, not HTTP request headers.
        flags.keys.removeAll { it.lowercase(Locale.ROOT).startsWith("x-drm-") || it.lowercase(Locale.ROOT) in CONTROL_FLAGS }
        if (yc) {
            val response = api.read(urls.firstOrNull() ?: return emptyList(), flags + ("User-Agent" to "okhttp/3.14.9"), limit = 2 * 1024 * 1024)
            val key = (ycKey + response.timestamp).toByteArray(Charsets.UTF_8)
            val bytes = Base64Compat.decode(response.body)
            val decoded = ByteArray(bytes.size) { index -> (bytes[index].toInt() xor key[index % key.size].toInt()).toByte() }
            return GenralApi.decodePage(decoded.toString(Charsets.UTF_8)).rows.take(16)
                .flatMap { server(it, settings, depth + 1) }
        }
        return urls.flatMap { address ->
            val url = address.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
                ?: return@flatMap emptyList()
            val page = web || find.isNotBlank() || PAGE.containsMatchIn(url.encodedPath) ||
                url.host in setOf("youtube.com", "www.youtube.com", "youtu.be", "player.kick.com")
            if (page) resolvePage(url.toString(), flags, label, row.text("commentary"), settings, depth)
            else {
                val hint = if (multi || customId != null || raw.startsWith("id=") || raw.startsWith("stream=") || legacy ||
                    url.encodedPath.endsWith(".json", true)) "hls" else row.text("format")
                listOf(Stream(url.toString(), detectStreamFormat(hint, url.toString()), label,
                    row.text("commentary"), flags.toMap(), row.time("expires")?.takeIf { it >= 1_000_000_000_000L }))
            }
        }
    }

    private fun resolvePage(url: String, headers: Map<String, String>, label: String, commentary: String?,
                            settings: JSONObject, depth: Int): List<Stream> {
        if (depth > 2) return emptyList()
        val response = api.read(url, headers, limit = 2 * 1024 * 1024)
        val body = response.body.trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (body.startsWith("#EXTM3U")) return listOf(Stream(url, Format.HLS, label, commentary, headers))
        if (body.contains("<MPD")) return listOf(Stream(url, Format.DASH, label, commentary, headers))
        if (body.startsWith("{") || body.startsWith("[")) {
            val nested = runCatching { GenralApi.decodePage(body) }.getOrNull()
            val rows = nested?.rows.orEmpty().flatMap { it.servers().ifEmpty { listOf(it) } }.take(16)
            if (rows.isNotEmpty()) return rows.flatMap { server(it, settings, depth + 1) }
        }
        val text = GenralApi.slashes(body).replace("&amp;", "&")
        val absolute = MEDIA_URL.findAll(text).map { it.value }.toList()
        val sources = SOURCE.findAll(text).mapNotNull { match ->
            url.toHttpUrlOrNull()?.resolve(match.groupValues[1])?.toString()
        }.toList()
        val media = (absolute + sources).distinct().filter {
            it.toHttpUrlOrNull()?.let { parsed -> MEDIA_EXTENSION.containsMatchIn(parsed.encodedPath) } == true
        }.take(16)
        if (media.isNotEmpty()) return media.map {
            Stream(it, detectStreamFormat(null, it), label, commentary, headers + ("Referer" to url))
        }
        for (frame in FRAME.findAll(text).take(2)) {
            val address = url.toHttpUrlOrNull()?.resolve(frame.groupValues[1])?.toString() ?: continue
            if (address == url) continue
            val streams = runCatching { resolvePage(address, headers + ("Referer" to url), label, commentary, settings, depth + 1) }
                .getOrDefault(emptyList())
            if (streams.isNotEmpty()) return streams
        }
        return emptyList()
    }

    companion object {
        private val PAGE = Regex("(?i)(?:\\.html?$|\\.php$|/embed|/watch)")
        private val MEDIA_EXTENSION = Regex("(?i)\\.(m3u8|mpd|mp4|mkv|webm|css)$")
        private val MEDIA_URL = Regex("""https?://[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
        private val SOURCE = Regex("""<(?:video|source)\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val FRAME = Regex("""<iframe\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val CONTROL_FLAGS = setOf("find", "web", "use-jwp", "use-p2p", "use-token", "use-replace",
            "use-multi-hosts", "use-yc", "yc-key", "use-tk", "edge-api-url", "key", "id", "streamkey")

        internal fun headers(row: JSONObject): MutableMap<String, String> {
            val raw = row.opt("http-headers") ?: row.opt("headers")
            val value = if (raw is JSONObject) raw else {
                val text = raw?.toString().orEmpty()
                runCatching { JSONTokener(text).nextValue() as JSONObject }.getOrElse {
                    runCatching { JSONObject(text.replace("\\\"", "\"").replace("\\/", "/")) }.getOrNull()
                }
            }
            val result = linkedMapOf<String, String>()
            if (value != null) for (key in value.keys()) {
                val element = value.opt(key)
                if (element is String || element is Number || element is Boolean) {
                    val name = when (key.lowercase(Locale.ROOT)) {
                        "user-agent" -> "User-Agent"
                        "referer" -> "Referer"
                        "origin" -> "Origin"
                        "cookie" -> "Cookie"
                        "authorization" -> "Authorization"
                        "streamkey" -> "streamKey"
                        else -> key.lowercase(Locale.ROOT)
                    }
                    val content = GenralApi.slashes(element.toString())
                    if (GenralApi.safeHeader(name, content)) result[name] = content
                }
            }
            for ((name, field) in listOf("User-Agent" to "userAgent", "Referer" to "Referer")) {
                row.text(field)?.takeIf { GenralApi.safeHeader(name, it) }?.let { result.putIfAbsent(name, it) }
            }
            // Transport-owned headers cannot be supplied by a catalog row.
            result.keys.removeAll { it.lowercase(Locale.ROOT) in setOf("host", "connection", "content-length", "transfer-encoding", "range") }
            return result
        }

        internal fun multiUrls(path: String, address: String, key: String, hosts: String): List<String> {
            if (!path.startsWith('/') || path.startsWith("//") || key.isBlank()) return emptyList()
            val token = digest("MD5", "$address:$key")
            return hosts.split('|').mapNotNull { host -> host.toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.username.isEmpty() && it.password.isEmpty()
            }?.let {
                (host.trimEnd('/') + path).toHttpUrlOrNull()?.newBuilder()?.addQueryParameter("token", token)
                    ?.addQueryParameter("ip", address)?.build()?.toString()
            } }.distinct().take(8)
        }

        internal fun signedUrl(base: String, identity: String, address: String, key: String,
                               seconds: Long = System.currentTimeMillis() / 1000,
                               nonce: String = GenralApi.hex(ByteArray(16).also { SecureRandom().nextBytes(it) })): String {
            require(identity.matches(Regex("[A-Za-z0-9_-]+")) && key.isNotBlank())
            val start = seconds - 300
            val end = start + 10_800
            val signature = digest("SHA-1", "$identity$address$start$end$key$nonce")
            val url = (base.trimEnd('/') + "/$identity/index.m3u8").toHttpUrlOrNull()
            require(url != null && url.username.isEmpty() && url.password.isEmpty())
            return url.newBuilder().addQueryParameter("token", "$signature-$nonce-$end-$start")
                .addQueryParameter("remote", address).build().toString()
        }

        private fun digest(algorithm: String, value: String) = GenralApi.hex(MessageDigest.getInstance(algorithm)
            .digest(value.toByteArray(Charsets.UTF_8)))

        private fun playerToken(): String {
            val time = System.currentTimeMillis()
            val text = "$time|29CA406BCB43A33B2FECBD228BDDC7A1E11E772D|$time|55293257|55293257|GENRAL TV|" +
                SimpleDateFormat("dd-MM-yyyy HH:mm:ssZ", Locale.ENGLISH).format(Date(time))
            val key = "12hBSGGppKSN(6ZVGSZ0jsJZTQtvzdbzun43FVAZ873HHBDQZ9JQ365FA0_b".toByteArray(Charsets.UTF_8)
            val bytes = text.toByteArray(Charsets.UTF_8)
            return Base64Compat.encode(ByteArray(bytes.size) { index ->
                (bytes[index].toInt() xor key[index % key.size].toInt()).toByte()
            }).trimEnd('=').reversed()
        }
    }
}
