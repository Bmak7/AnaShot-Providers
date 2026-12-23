package adapters

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.IDN
import java.util.concurrent.TimeUnit

/**
 * Routing published by Yacine config service. Catalog and playback services can use
 * separate hosts, backup pools, and schemes.
 */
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

    fun invalidate() = synchronized(lock) {
        lastAttempt = null
    }

    fun bases(candidates: List<String>, path: String): List<String> =
        bases(candidates, playback = PLAYBACK_PATH.matches(path.trim('/')))

    fun bases(candidates: List<String>, playback: Boolean): List<String> = synchronized(lock) {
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
        val preferredScheme = if (playback) config.playbackScheme else config.catalogScheme
        val fallbackScheme = if (preferredScheme == "http") "https" else "http"
        val routedBases = (if (playback) {
            listOfNotNull(config.playbackHost, config.apiHost) + config.playbackBackups
        } else {
            listOfNotNull(config.catalogHost, config.apiHost) + config.catalogBackups
        }).distinct().map { host -> "$preferredScheme://$host/api" }

        // For catalog requests, prefer routing's catalog_host first (covers Remote Config 403/outages).
        // For playback requests, keep fresh Firebase/active candidates first and merge routing hosts
        // right behind them so a lagging playback_host never wipes out a live Firebase host.
        val merged = if (playback) {
            candidates.take(2) + routedBases + candidates.drop(2)
        } else {
            routedBases + candidates
        }

        return merged.flatMap { base ->
            val parsed = base.toHttpUrlOrNull() ?: return@flatMap emptyList()
            listOf(preferredScheme, fallbackScheme).map { scheme ->
                parsed.newBuilder()
                    .scheme(scheme)
                    .port(if (scheme == "https") 443 else 80)
                    .build()
                    .toString()
                    .trimEnd('/')
            }
        }.distinct()
    }

    private data class Config(
        val revision: Long = 0,
        val apiHost: String? = null,
        val catalogHost: String? = null,
        val playbackHost: String? = null,
        val catalogBackups: List<String> = emptyList(),
        val playbackBackups: List<String> = emptyList(),
        val catalogScheme: String = "https",
        val playbackScheme: String = "http",
        val refreshSeconds: Int = 30
    )

    private fun validHost(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hostPart = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed.toHttpUrlOrNull()?.host ?: return null
        } else {
            trimmed.substringBefore('/').substringBefore(':')
        }
        val ascii = runCatching { IDN.toASCII(hostPart.trim(), IDN.USE_STD3_ASCII_RULES) }.getOrNull() ?: return null
        return ascii.takeIf { it.length <= 253 && HOST.matches(it) }
    }

    private fun hostList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { idx ->
            validHost(array.optString(idx).takeIf { !array.isNull(idx) })
        }.distinct()
    }

    private fun parse(body: String): Config? = runCatching {
        val root = JSONObject(body)
        fun text(key: String) = root.text(key)
        require(text("schema_version") == "1")
        val revision = text("revision")?.toLongOrNull()?.takeIf { it >= 1 } ?: return null
        val scheme = text("api_scheme")?.takeIf { it in SCHEMES } ?: "http"
        val catalog = text("catalog_scheme")?.takeIf { it in SCHEMES } ?: "https"
        val playback = text("playback_scheme")?.takeIf { it in SCHEMES } ?: scheme
        val apiHost = validHost(text("api_host"))
        val catalogHost = validHost(text("catalog_host"))
        val playbackHost = validHost(text("playback_host"))
        val recovery = root.optJSONObject("recovery")
        val catalogBackups = hostList(recovery?.optJSONArray("catalog_backups"))
        val playbackBackups = hostList(recovery?.optJSONArray("playback_backups"))
        val refresh = text("refresh_seconds")?.toIntOrNull()?.takeIf { it in 10..3600 } ?: 30
        Config(
            revision = revision,
            apiHost = apiHost,
            catalogHost = catalogHost,
            playbackHost = playbackHost,
            catalogBackups = catalogBackups,
            playbackBackups = playbackBackups,
            catalogScheme = catalog,
            playbackScheme = playback,
            refreshSeconds = refresh
        )
    }.getOrNull()

    companion object {
        const val CONFIG_URL = "https://ostoraapptv.com/yacine-config.json"
        private const val MAX_BYTES = 8192L
        private val SCHEMES = setOf("http", "https")
        private val PLAYBACK_PATH = Regex("(?:channel|event)/[^/]+")
        private val HOST = Regex("[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")
    }
}
