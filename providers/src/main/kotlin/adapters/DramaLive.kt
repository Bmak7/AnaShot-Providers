package adapters

import app.anashot.api.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** FG's public M3U export, or a playlist URL supplied by its owner. */
class DramaLive private constructor(private val playlist: HttpUrl?) : ChannelsOnly, ConfigurableFeed {
    constructor() : this(null)
    override val id = "dramalive"
    override val version = 1
    override val configured get() = playlist != null
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).followSslRedirects(false).build()
    }
    @Volatile private var streams = emptyMap<String, Stream>()

    override fun withEndpoint(httpsBase: String): DramaLive {
        val input = httpsBase.trim()
        val url = if (input.matches(Regex("[a-zA-Z0-9]{1,64}"))) {
            "https://fgcode.store/link/api.php/get?code=$input".toHttpUrl()
        } else input.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
        return DramaLive(url)
    }

    override fun selfTest() {
        check(parse("#EXTM3U\n#EXTINF:-1,TV\nhttps://example.org/live.m3u8",
            "https://example.org/".toHttpUrl()).values.single().format == Format.HLS)
    }

    override fun listMatches(windowUtc: WindowUtc) = emptyList<Match>()

    @Synchronized override fun listChannels(): List<Channel> {
        val url = playlist ?: return emptyList()
        val request = Request.Builder().url(url).build()
        val channels = client.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val source = checkNotNull(response.body).source()
            check(!source.request(8L * 1024 * 1024 + 1)) { "Playlist too large" }
            parse(source.readUtf8(), response.request.url)
        }
        streams = channels.mapKeys { it.key.ref }
        return channels.keys.toList()
    }

    override fun resolve(eventRef: String): List<Stream> = listOfNotNull(streams[eventRef])

    internal fun parse(text: String, base: HttpUrl): Map<Channel, Stream> {
        val lines = text.removePrefix("\uFEFF").lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.iterator()
        require(lines.hasNext() && lines.next().startsWith("#EXTM3U")) { "Expected an M3U playlist" }
        val result = linkedMapOf<Channel, Stream>()
        val attributes = Regex("""([\w-]+)="([^"]*)"""", RegexOption.IGNORE_CASE)
        val digest = MessageDigest.getInstance("SHA-256")
        var info: String? = null
        for (line in lines) {
            if (line.startsWith("#EXTINF:")) {
                info = line.takeIf { it.length <= 8192 }
                continue
            }
            if (line.startsWith('#')) continue
            val meta = info ?: continue
            info = null
            if (line.length > 8192 || '|' in line || !line.startsWith("https://", true) &&
                !line.startsWith("http://", true) && base.host == "fgcode.store") continue
            val url = base.resolve(line) ?: continue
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
            val group = attrs["group-title"]?.takeIf { it.isNotBlank() }
            val ref = digest.digest(url.toString().toByteArray()).joinToString("") {
                (it.toInt() and 255).toString(16).padStart(2, '0')
            }
            val format = when (url.encodedPath.substringAfterLast('.').lowercase()) {
                "m3u8" -> Format.HLS
                "mpd" -> Format.DASH
                "mp4" -> Format.MP4
                else -> Format.AUTO
            }
            result[Channel(ref, name.take(160), group?.take(120), logo)] = Stream(url.toString(), format)
            if (result.size == 2000) break
        }
        return result
    }
}
