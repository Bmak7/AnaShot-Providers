package adapters

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.IDN
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Routing published by the private HMAC-signed AnaShot router (primary) with automatic
 * fallback to ostoraapptv.com. Supports both string and {host, scheme} backup entries.
 */
internal class YacineRouting(
    client: OkHttpClient,
    private val configUrl: String = CONFIG_URL,
    private val clock: () -> Long = System::currentTimeMillis,
    privateRouterUrl: String? = null,
    privateRouterSecret: String? = null,
    private val clientId: String = DEFAULT_CLIENT_ID
) {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val effectivePrivateUrl: String? =
        privateRouterUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (configUrl == CONFIG_URL) decodeMasked(yacineRouterUrlMask, "anashot-rt-url-v1") else null

    private val effectivePrivateSecret: String? =
        privateRouterSecret?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (configUrl == CONFIG_URL) decodeMasked(yacineRouterSecretMask, "anashot-rt-sec-v1") else null

    private val lock = Any()
    private var lastAttempt: Long? = null
    private var config = Config()
    private var lastConfigSource: String? = null

    fun invalidate() = synchronized(lock) {
        lastAttempt = null
    }

    fun bases(candidates: List<String>, path: String): List<String> =
        bases(candidates, playback = PLAYBACK_PATH.matches(path.trim('/')))

    fun bases(candidates: List<String>, playback: Boolean): List<String> = synchronized(lock) {
        val now = clock()
        if (lastAttempt == null || now - lastAttempt!! >= config.refreshSeconds * 1000L) {
            lastAttempt = now
            refreshLocked(now)
        }
        val preferredScheme = if (playback) config.playbackScheme else config.catalogScheme
        val fallbackScheme = if (preferredScheme == "http") "https" else "http"
        val routedEntries = if (playback) {
            buildList {
                config.playbackHost?.let { add(HostEntry(it, config.playbackScheme)) }
                config.apiHost?.let { add(HostEntry(it, config.playbackScheme)) }
                addAll(config.playbackBackups)
            }
        } else {
            // Prefer native direct hosts (e.g. xxx99.ycnapi.com in catalog_backups) ahead of
            // third-party cached *.workers.dev mirrors which frequently serve stale channel IDs.
            val combined = buildList {
                config.catalogHost?.let { add(HostEntry(it, config.catalogScheme)) }
                config.apiHost?.let { add(HostEntry(it, config.catalogScheme)) }
                addAll(config.catalogBackups)
            }
            val direct = combined.filterNot { it.host.endsWith(".workers.dev") }
            val workers = combined.filter { it.host.endsWith(".workers.dev") }
            direct + workers
        }
        val routedBases = routedEntries
            .distinctBy { it.host }
            .map { entry -> "${entry.scheme}://${entry.host}/api" }

        // For catalog requests, prefer routing's catalog hosts first (covers Remote Config 403/outages).
        // For playback requests, keep fresh Firebase/active candidates first and merge routing hosts
        // right behind them so a lagging playback_host never wipes out a live Firebase host.
        val merged = if (playback) {
            candidates.take(2) + routedBases + candidates.drop(2)
        } else {
            routedBases + candidates
        }

        return merged.flatMap { base ->
            val parsed = base.toHttpUrlOrNull() ?: return@flatMap emptyList()
            val entryPreferred = if (parsed.scheme == "http" || parsed.scheme == "https") parsed.scheme else preferredScheme
            val schemes = if (playback) listOf(preferredScheme, fallbackScheme) else listOf(entryPreferred, if (entryPreferred == "http") "https" else "http")
            schemes.distinct().map { scheme ->
                parsed.newBuilder()
                    .scheme(scheme)
                    .port(if (scheme == "https") 443 else 80)
                    .build()
                    .toString()
                    .trimEnd('/')
            }
        }.distinct()
    }

    private fun refreshLocked(nowMs: Long) {
        val privUrl = effectivePrivateUrl
        val privSecret = effectivePrivateSecret
        if (!privUrl.isNullOrBlank() && !privSecret.isNullOrBlank()) {
            val privConfig = fetchConfig(privUrl, privSecret, nowMs)
            if (privConfig != null) {
                if (lastConfigSource != "private" || privConfig.revision >= config.revision) {
                    config = privConfig
                    lastConfigSource = "private"
                }
                return
            }
        }
        val fallbackConfig = fetchConfig(configUrl, secret = null, nowMs = nowMs)
        if (fallbackConfig != null) {
            if (lastConfigSource != "public" || fallbackConfig.revision >= config.revision) {
                config = fallbackConfig
                lastConfigSource = "public"
            }
        }
    }

    private fun fetchConfig(url: String, secret: String?, nowMs: Long): Config? {
        val parsedUrl = url.toHttpUrlOrNull() ?: return null
        return try {
            val builder = Request.Builder()
                .url(parsedUrl)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
            if (!secret.isNullOrBlank()) {
                val ts = (nowMs / 1000L).toString()
                val path = parsedUrl.encodedPath
                val sig = hmacSha256Hex(secret, "$clientId:$ts:$path")
                builder
                    .header("X-AnaShot-Client", clientId)
                    .header("X-AnaShot-Ts", ts)
                    .header("X-AnaShot-Sig", sig)
            }
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val source = response.body?.source() ?: return null
                source.request(MAX_BYTES + 1)
                if (source.buffer.size > MAX_BYTES) return null
                parse(source.readUtf8())
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal data class HostEntry(val host: String, val scheme: String)

    private data class Config(
        val revision: Long = 0,
        val apiHost: String? = null,
        val catalogHost: String? = null,
        val playbackHost: String? = null,
        val catalogBackups: List<HostEntry> = emptyList(),
        val playbackBackups: List<HostEntry> = emptyList(),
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
        val lower = ascii.lowercase(Locale.ROOT)
        return lower.takeIf { it.length <= 253 && HOST.matches(it) }
    }

    private fun hostEntries(array: JSONArray?, defaultScheme: String): List<HostEntry> {
        if (array == null) return emptyList()
        val seen = mutableSetOf<String>()
        val out = mutableListOf<HostEntry>()
        for (idx in 0 until array.length()) {
            if (array.isNull(idx)) continue
            val elem = array.opt(idx) ?: continue
            val entry = when (elem) {
                is JSONObject -> {
                    val raw = elem.text("host") ?: elem.text("url")
                    val host = validHost(raw) ?: continue
                    val rawScheme = elem.text("scheme")?.lowercase(Locale.ROOT)?.takeIf { it in SCHEMES }
                        ?: raw?.toHttpUrlOrNull()?.scheme?.takeIf { it in SCHEMES }
                        ?: defaultScheme
                    HostEntry(host, rawScheme)
                }
                else -> {
                    val raw = elem.toString().trim()
                    val host = validHost(raw) ?: continue
                    val rawScheme = raw.toHttpUrlOrNull()?.scheme?.takeIf { it in SCHEMES } ?: defaultScheme
                    HostEntry(host, rawScheme)
                }
            }
            if (seen.add(entry.host)) out += entry
        }
        return out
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
        val catalogBackups = hostEntries(recovery?.optJSONArray("catalog_backups"), catalog)
        val playbackBackups = hostEntries(recovery?.optJSONArray("playback_backups"), playback)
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
        private const val DEFAULT_CLIENT_ID = "anashot"
        private const val MAX_BYTES = 12288L
        private val SCHEMES = setOf("http", "https")
        private val PLAYBACK_PATH = Regex("(?:channel|event)/[^/]+")
        private val HOST = Regex("[a-z0-9-]+(?:\\.[a-z0-9-]+)+")

        internal fun hmacSha256Hex(secret: String, message: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
            return sb.toString()
        }

        private fun decodeMasked(hex: String, salt: String): String? {
            if (hex.isBlank() || hex.length % 2 != 0) return null
            return runCatching {
                val key = salt.toByteArray(Charsets.UTF_8)
                val out = ByteArray(hex.length / 2)
                for (i in out.indices) {
                    val hi = Character.digit(hex[i * 2], 16)
                    val lo = Character.digit(hex[i * 2 + 1], 16)
                    if (hi < 0 || lo < 0) return null
                    val byteVal = (hi shl 4) or lo
                    out[i] = (byteVal xor (key[i % key.size].toInt() and 0xFF)).toByte()
                }
                String(out, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            }.getOrNull()
        }

        private const val HEX = "0123456789abcdef"
    }
}
