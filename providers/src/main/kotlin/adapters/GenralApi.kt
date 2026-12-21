/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from AnaStream GenralTvApi.kt, revision be364833c330930ccde8bda415d830dbaf21536b.
 * Copyright (C) 2026 Bmak7 and AnaStream contributors.
 */
package adapters

import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Read-only live catalog transport. The installation identity belongs to this extension. */
internal class GenralApi(
    client: OkHttpClient = OkHttpClient(),
    private val overrideBase: String = "",
    private val bootstrapUrl: String = BOOTSTRAP,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val http = client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    private var installation = UUID.randomUUID().toString()
    private var discovered = DEFAULT_API
    private var discoveryAt: Long? = null
    private val cache = linkedMapOf<String, Pair<Long, Page>>()
    private var settingsCache: Pair<Long, JSONObject>? = null
    private var addressCache: Pair<Long, String>? = null

    data class Page(val rows: List<JSONObject>, val next: String = "")
    data class Response(val body: String, val timestamp: String)

    @Synchronized
    fun attachStorage(directory: File) {
        directory.mkdirs()
        val file = File(directory, "installation")
        val saved = runCatching { file.readText().trim() }.getOrNull()
        if (saved != null && runCatching { UUID.fromString(saved) }.isSuccess) {
            installation = saved
        } else {
            val temp = File.createTempFile("installation-", ".tmp", directory)
            try {
                temp.writeText(installation)
                check(temp.renameTo(file))
            } finally { temp.delete() }
        }
    }

    private fun discover() {
        if (overrideBase.isNotBlank()) return
        if (discoveryAt?.let { now() - it in 0 until 3_600_000L } == true) return
        try {
            val body = read(bootstrapUrl, timeoutSeconds = 4, limit = 256 * 1024).body
            val origin = Regex("""<p\b[^>]*\bid\s*=\s*["']url_v3["'][^>]*>([^<]+)</p>""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1)?.trim()?.toHttpUrlOrNull()
            if (origin != null && origin.isHttps && origin.username.isEmpty() && origin.password.isEmpty()) {
                discovered = origin.newBuilder().encodedPath(API_PATH).query(null).fragment(null).build().toString()
                discoveryAt = now()
            } else discoveryAt = now() - 3_540_000L
        } catch (_: IOException) { discoveryAt = now() - 3_540_000L }
    }

    fun absolute(path: String): String {
        val base = (overrideBase.ifBlank { discovered }).trimEnd('/')
        val value = slashes(path).trim()
        return (if (value.startsWith('/')) base + value else value).toHttpUrlOrNull()
            ?.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.toString()
            ?: throw IOException("Invalid GENRAL TV URL")
    }

    fun image(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            if (path.startsWith("//")) "https:$path" else absolute(path)
        }.getOrNull()
    }

    @Synchronized
    fun page(path: String, fresh: Boolean = false): Page {
        discover()
        val url = absolute(path)
        val base = (overrideBase.ifBlank { discovered }).toHttpUrlOrNull() ?: throw IOException("Invalid API base")
        val target = url.toHttpUrlOrNull() ?: throw IOException("Invalid API address")
        // Pagination may be absolute, but catalog authentication stays on the configured API.
        require(target.scheme == base.scheme && target.host == base.host && target.port == base.port &&
            target.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/"))
        if (!fresh) cache[url]?.takeIf { now() - it.first in 0 until 30_000L }?.let { return it.second }
        val response = read(url, headers = mapOf(
            "x-app-id" to installation,
            "x-v3-token" to token(installation, now() / 1000)
        ))
        val page = decodePage(response.body)
        if (cache.size >= 32) cache.remove(cache.keys.first())
        cache[url] = now() to page
        return page
    }

    @Synchronized
    fun settings(): JSONObject {
        settingsCache?.takeIf { now() - it.first in 0 until 600_000L }?.let { return it.second }
        val row = page("/settings/app.php?v=").rows.firstOrNull()
            ?: throw IOException("GENRAL TV settings unavailable")
        val result = JSONObject()
        for (key in listOf("user_agent", "remote_url", "remote_key", "remote_url_2", "remote_key_2",
            "remote_addr_url", "stream_hosts", "stream_key", "replace", "with")) {
            result.put(key, unwrap(row.value(key)))
        }
        settingsCache = now() to result
        return result
    }

    @Synchronized
    fun address(): String {
        addressCache?.takeIf { now() - it.first in 0 until 20_000L }?.let { return it.second }
        val endpoint = settings().value("remote_addr_url").toHttpUrlOrNull()
            ?: throw IOException("GENRAL TV address endpoint unavailable")
        val value = read(endpoint.toString(), limit = 256).body.trim()
        require(value.length in 3..64 && value.matches(Regex("[0-9a-fA-F:.]+")))
        addressCache = now() to value
        return value
    }

    fun read(url: String, headers: Map<String, String> = emptyMap(), timeoutSeconds: Long = 10,
             limit: Int = 12 * 1024 * 1024): Response {
        require(isAllowedStreamUrl(url))
        val headerBuilder = okhttp3.Headers.Builder().add("User-Agent", "okhttp/5.1.0")
        for ((key, value) in headers) {
            require(safeHeader(key, value))
            headerBuilder.removeAll(key)
            headerBuilder.addUnsafeNonAscii(key, value)
        }
        val request = Request.Builder().url(url).headers(headerBuilder.build()).build()
        val transport = if (timeoutSeconds == 10L) http else http.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS).build()
        transport.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GENRAL TV HTTP ${response.code}")
            val source = response.body?.source() ?: throw IOException("Empty GENRAL TV response")
            source.request(limit.toLong() + 1)
            if (source.buffer.size > limit) throw IOException("GENRAL TV response too large")
            return Response(source.readUtf8(), response.header("t").orEmpty())
        }
    }

    companion object {
        const val API_PATH = "/genral/api/v3"
        const val DEFAULT_API = "https://free-fow-fty-fb.find-too-kango-mango.lol/genral/api/v3"
        const val BOOTSTRAP = "https://posta13.blogspot.com/p/httpsk8500.html"
        private const val ENVELOPE_KEY = "yNPSFW@;Au,!ir%2"

        fun token(identity: String, seconds: Long): String {
            val message = "GENRAL TV|com.genraltvpro.app|2.19|29CA406BCB43A33B2FECBD228BDDC7A1E11E772D|${seconds / 300}"
            return Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(identity.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                hex(doFinal(message.toByteArray(Charsets.UTF_8)))
            }
        }

        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        fun slashes(value: String): String {
            var text = value
            repeat(4) { text = text.replace("\\/", "/") }
            return text
        }
        fun JSONObject.value(key: String) = slashes(text(key).orEmpty()).trim()
        fun safeHeader(key: String, value: String) = key.matches(Regex("[A-Za-z0-9-]+")) &&
            value.none { it == '\r' || it == '\n' || it == '\u0000' }

        fun unwrap(value: String): String {
            var text = value.trim()
            repeat(2) {
                if (text.startsWith('"')) text = runCatching { JSONTokener(text).nextValue() as String }.getOrDefault(text)
            }
            if (text.length < 44 || !text.matches(Regex("[A-Za-z0-9+/=\\s]+"))) return text
            return runCatching {
                val bytes = Base64Compat.decode(text)
                if (bytes.size < 32 || bytes.size % 16 != 0) return text
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(MessageDigest.getInstance("SHA-256")
                    .digest(ENVELOPE_KEY.toByteArray(Charsets.UTF_8)), "AES"), IvParameterSpec(bytes.copyOfRange(0, 16)))
                cipher.doFinal(bytes.copyOfRange(16, bytes.size)).toString(Charsets.UTF_8)
            }.getOrDefault(text)
        }

        fun decodePage(text: String): Page {
            var current: Any = runCatching { JSONTokener(unwrap(text)).nextValue() }.getOrNull()
                ?: throw IOException("Invalid GENRAL TV catalog")
            var next = ""
            repeat(8) {
                when (val row = current) {
                    is String -> current = runCatching { JSONTokener(unwrap(row)).nextValue() }.getOrNull()
                        ?: throw IOException("Invalid GENRAL TV envelope")
                    is JSONArray -> return Page(row.rows(), next)
                    is JSONObject -> {
                        row.text("nextPage")?.let { next = it }
                        if (row.has("message") && !row.has("data") && !row.has("servers"))
                            throw IOException("GENRAL TV rejected the catalog request")
                        current = row.opt("data") ?: row.opt("matches") ?: return Page(listOf(row), next)
                    }
                    else -> throw IOException("Invalid GENRAL TV catalog")
                }
            }
            throw IOException("GENRAL TV envelope nested too deeply")
        }

        fun JSONObject.servers(): List<JSONObject> {
            val raw = opt("servers") ?: return emptyList()
            return runCatching {
                (if (raw is String) JSONTokener(unwrap(raw)).nextValue() else raw) as? JSONArray
            }.getOrNull()?.rows().orEmpty()
        }
    }
}
