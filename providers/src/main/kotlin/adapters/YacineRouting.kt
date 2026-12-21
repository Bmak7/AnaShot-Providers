package adapters

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.IDN
import java.util.concurrent.TimeUnit

/** Routing published by Yacine 3.4. Catalog and playback services can use different schemes. */
internal class YacineRouting(
    client: OkHttpClient,
    private val configUrl: String = CONFIG_URL,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    private val lock = Any()
    private var lastAttempt: Long? = null
    private var config = Config()

    fun bases(candidates: List<String>, path: String): List<String> = synchronized(lock) {
        val now = clock()
        if (lastAttempt == null || now - lastAttempt!! >= config.refreshSeconds * 1000L) {
            lastAttempt = now
            try {
                val request = Request.Builder()
                    .url(configUrl)
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val source = response.body?.source()
                        if (source != null) {
                            source.request(MAX_BYTES + 1)
                            if (source.buffer.size <= MAX_BYTES) {
                                parse(source.readUtf8())?.takeIf { it.revision >= config.revision }
                                    ?.let { config = it }
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Keep the last valid routing during a config outage.
            }
        }
        val preferredScheme = if (PLAYBACK_PATH.matches(path.trim('/'))) config.playbackScheme else config.catalogScheme
        val fallbackScheme = if (preferredScheme == "http") "https" else "http"
        val primary = candidates.mapNotNull { base ->
            val builder = base.toHttpUrlOrNull()?.newBuilder() ?: return@mapNotNull null
            builder.scheme(preferredScheme).port(if (preferredScheme == "https") 443 else 80)
            config.host?.let { builder.host(it) }
            builder.build().toString().trimEnd('/')
        }
        val secondary = candidates.mapNotNull { base ->
            val builder = base.toHttpUrlOrNull()?.newBuilder() ?: return@mapNotNull null
            builder.scheme(fallbackScheme).port(if (fallbackScheme == "https") 443 else 80)
            config.host?.let { builder.host(it) }
            builder.build().toString().trimEnd('/')
        }
        return (primary + secondary).distinct()
    }

    private data class Config(
        val revision: Long = 0,
        val host: String? = null,
        val catalogScheme: String = "https",
        val playbackScheme: String = "http",
        val refreshSeconds: Int = 60
    )

    private fun parse(body: String): Config? = runCatching {
        val root = JSONObject(body)
        fun text(key: String) = root.text(key)
        require(text("schema_version") == "1")
        val revision = text("revision")?.toLongOrNull()?.takeIf { it >= 1 } ?: return null
        val scheme = text("api_scheme")?.takeIf { it in SCHEMES } ?: return null
        val catalog = text("catalog_scheme") ?: "https"
        val playback = text("playback_scheme") ?: scheme
        require(catalog in SCHEMES && playback in SCHEMES)
        val host = text("api_host")?.let { raw ->
            val ascii = IDN.toASCII(raw.trim(), IDN.USE_STD3_ASCII_RULES)
            require(ascii.length <= 253 && HOST.matches(ascii))
            ascii
        }
        val refresh = text("refresh_seconds")?.toIntOrNull()?.takeIf { it in 60..3600 } ?: return null
        Config(revision, host, catalog, playback, refresh)
    }.getOrNull()

    companion object {
        const val CONFIG_URL = "https://ostoraapptv.com/yacine-config.json"
        private const val MAX_BYTES = 8192L
        private val SCHEMES = setOf("http", "https")
        private val PLAYBACK_PATH = Regex("(?:channel|event)/[^/]+")
        private val HOST = Regex("[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")
    }
}
