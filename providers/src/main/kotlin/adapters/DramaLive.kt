package adapters

import app.anashot.api.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Native FG catalog with an optional owner-supplied M3U playlist. */
class DramaLive internal constructor(
    private val playlist: HttpUrl?, private val client: OkHttpClient,
    private val fg: DramaLiveApi = DramaLiveApi(client = client)
) : ChannelsOnly, ConfigurableFeed {
    constructor() : this(null, OkHttpClient.Builder()
        .callTimeout(15, TimeUnit.SECONDS).followSslRedirects(false).build())
    override val id = "dramalive"
    override val version = 3
    override val configured get() = true
    @Volatile private var streams = emptyMap<String, Stream>()

    override fun withEndpoint(httpsBase: String): DramaLive {
        var input = httpsBase.trim()
        if (input.matches(Regex("[a-zA-Z0-9]{1,64}"))) {
            return DramaLive(null, client, DramaLiveApi(code = input, client = client))
        }
        if (input.startsWith("fgcode.org/", true) || input.startsWith("fgcode.store/", true)) input = "https://$input"
        val url = input.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
        val code = when {
            url.host == "fgcode.org" && url.port == 443 && url.query == null -> url.pathSegments.singleOrNull()
            url.host == "fgcode.store" && url.encodedPath == "/link/api.php/get" -> url.queryParameter("code")
            else -> null
        }
        if (code != null) {
            require(code.matches(Regex("[a-zA-Z0-9]{1,64}")))
            return DramaLive(null, client, DramaLiveApi(code = code, client = client))
        }
        return DramaLive(url, client)
    }

    override fun selfTest() {
        check(parse("#EXTM3U\n#EXTINF:-1,TV\nhttps://example.org/live.m3u8",
            "https://example.org/".toHttpUrl()).values.single().format == Format.HLS)
    }

    override fun listMatches(windowUtc: WindowUtc) = emptyList<Match>()

    @Synchronized override fun listChannels(): List<Channel> {
        val url = playlist ?: return fg.channels()
        val request = Request.Builder().url(url).build()
        val channels = client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Playlist service unavailable" }
            val source = checkNotNull(response.body).source()
            check(!source.request(8L * 1024 * 1024 + 1)) { "Playlist too large" }
            parse(source.readUtf8(), response.request.url)
        }
        streams = channels.mapKeys { it.key.ref }
        return channels.keys.toList()
    }

    override fun resolve(eventRef: String): List<Stream> {
        if (playlist == null) return fg.resolve(eventRef)
        if (streams.isEmpty() && configured) listChannels()
        return listOfNotNull(streams[eventRef])
    }

    private fun headerName(key: String): String? = when (key.lowercase()) {
        "user-agent", "http-user-agent" -> "User-Agent"
        "referer", "referrer", "http-referrer", "http-referer" -> "Referer"
        "origin", "http-origin" -> "Origin"
        else -> null
    }

    private fun putHeader(headers: MutableMap<String, String>, key: String, value: String): Boolean {
        val name = headerName(key) ?: return false
        if (value.isBlank() || value.length > 4096 || value.any { it.code < 32 || it.code == 127 }) return false
        headers[name] = value
        return true
    }

    internal fun parse(text: String, base: HttpUrl): Map<Channel, Stream> {
        val lines = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').lineSequence()
            .map { it.trim() }.filter { it.isNotEmpty() }.iterator()
        require(lines.hasNext() && lines.next().let { it == "#EXTM3U" || it.startsWith("#EXTM3U ") }) {
            "Expected an M3U playlist"
        }
        val result = linkedMapOf<Channel, Stream>()
        val attributes = Regex("""([\w-]+)="([^"]*)"""", RegexOption.IGNORE_CASE)
        val digest = MessageDigest.getInstance("SHA-256")
        var info: String? = null
        var headers = linkedMapOf<String, String>()
        var extraGroup: String? = null
        var unsupported = false
        for (line in lines) {
            if (line.startsWith("#EXTINF:")) {
                info = line.takeIf { it.length <= 8192 }
                headers = linkedMapOf()
                extraGroup = null
                unsupported = false
                continue
            }
            if (info != null && line.startsWith("#EXTVLCOPT:", true)) {
                val option = line.substringAfter(':')
                if ('=' in option && headerName(option.substringBefore('=')) != null) {
                    if (!putHeader(headers, option.substringBefore('='), option.substringAfter('='))) unsupported = true
                }
                continue
            }
            if (info != null && line.startsWith("#EXTGRP:")) {
                extraGroup = line.substringAfter(':').trim().takeIf { it.isNotBlank() }
                continue
            }
            if (info != null && line.startsWith("#KODIPROP:", true)) {
                // The current host cannot describe a DRM license or player-specific properties.
                unsupported = true
                continue
            }
            if (line.startsWith('#')) continue
            val meta = info ?: continue
            info = null
            if (unsupported || line.length > 8192) continue
            val address = line.substringBefore('|')
            if ('|' in line) {
                val pairs = line.substringAfter('|').split('&')
                if (pairs.any { pair ->
                    runCatching {
                        require('=' in pair)
                        val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
                        val value = URLDecoder.decode(pair.substringAfter('='), "UTF-8")
                        require(putHeader(headers, key, value))
                    }.isFailure
                }) continue
            }
            if (!address.startsWith("https://", true) && !address.startsWith("http://", true) &&
                base.host in setOf("fgcode.store", "fgcode.org")) continue
            val url = base.resolve(address) ?: continue
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) continue
            var quoted = false
            val comma = meta.indexOfFirst { if (it == '"') quoted = !quoted; it == ',' && !quoted }
            if (comma < 0) continue
            val attrs = attributes.findAll(meta.substring(0, comma)).associate {
                it.groupValues[1].lowercase() to it.groupValues[2].trim()
            }
            val name = meta.substring(comma + 1).trim().ifBlank { attrs["tvg-name"].orEmpty() }
            if (name.isBlank()) continue
            val logo = attrs["tvg-logo"]?.takeIf { it.startsWith("https://", true) }
            val group = attrs["group-title"]?.takeIf { it.isNotBlank() } ?: extraGroup
            // Distinct header variants may share a URL; their playback references must differ.
            val identity = url.toString() + headers.toSortedMap().entries.joinToString("") { "\n${it.key}:${it.value}" }
            val ref = digest.digest(identity.toByteArray(Charsets.UTF_8)).joinToString("") {
                (it.toInt() and 255).toString(16).padStart(2, '0')
            }
            val format = when (url.encodedPath.substringAfterLast('.').lowercase()) {
                "m3u8" -> Format.HLS
                "mpd" -> Format.DASH
                "mp4" -> Format.MP4
                else -> Format.AUTO
            }
            result[Channel(ref, name.take(160), group?.take(120), logo)] =
                Stream(url.toString(), format, headers = headers.toMap())
            if (result.size == 2000) break
        }
        return result
    }
}
