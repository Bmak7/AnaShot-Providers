/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from AnaStream's DramaLiveSource.kt. Copyright (C) 2026 Bmak7 and AnaStream contributors.
 */
package adapters

import app.anashot.api.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class DramaLiveApi(
    private val code: String = "232425",
    private val client: OkHttpClient = OkHttpClient(),
    private var live: String = LIVE,
    private var redirect: String = REDIRECT,
    private val settings: String? = MAIN
) {
    private val http = client.newBuilder().callTimeout(6, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
    private val device = UUID.randomUUID().toString()
    private var refreshAt = 0L
    private val cooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val catalogLock = Any()
    private var catalog = emptyList<Channel>()
    private var catalogAt = 0L

    @Synchronized private fun configure() {
        if (settings == null || System.currentTimeMillis() < refreshAt) return
        refreshAt = System.currentTimeMillis() + 60_000
        try {
            val cfg = post(settings, "getSettings", emptyMap(), http.newBuilder().callTimeout(3, TimeUnit.SECONDS).build())
                .optJSONObject("settings")?.optJSONObject("serverSettingsModel") ?: return
            cfg.optString("live_url").toHttpUrlOrNull()?.let { live = it.toString() }
            cfg.optString("redirect_url").toHttpUrlOrNull()?.let { redirect = it.toString() }
            refreshAt = System.currentTimeMillis() + 30 * 60_000
        } catch (_: IOException) { /* Keep the endpoints bundled with Drama Live 13.0.4. */ }
    }

    private fun api(path: String, params: Map<String, Any> = emptyMap(), redirected: Boolean = false): JSONObject {
        configure()
        return post(if (redirected) redirect else live, path, params)
    }

    private fun post(base: String, path: String, params: Map<String, Any>, transport: OkHttpClient = http): JSONObject {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        val data = JSONObject().apply {
            put("user_id", "${device}_notloggedin.com_dramalive3"); put("device_id", device)
            put("device_api", "31"); put("version_name", "189"); put("language", "en")
            put("timezone", java.util.TimeZone.getDefault().id); put("device_type", "phone")
            put("KEY_ACTIVATED_TYPE", code); put("store", "direct"); put("isStoreVersion", false)
            put("isPremium", false); put("isCoupon_active", false); put("hideAds", false)
            put("appCount", "{\"adsFailed\":0,\"adsLoaded\":0,\"adsShowed\":0,\"runCount\":1}")
            put("mainServer", settings ?: MAIN)
            params.forEach { (key, value) -> put(key, value) }
        }
        val request = Request.Builder().url("${base.trimEnd('/')}/$path").header("User-Agent", UA)
            .post(encrypt(data.toString()).toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        if ((cooldowns[request.url.host] ?: 0) > System.currentTimeMillis()) throw IOException("DramaLive service rate limited; try again later")
        return transport.newCall(request).execute().use { response ->
            if (response.code == 429) {
                val now = System.currentTimeMillis()
                val value = response.header("Retry-After")
                val seconds = value?.toLongOrNull()?.takeIf { it >= 0 }
                val retryAt = if (seconds != null) now + seconds.coerceAtMost((Long.MAX_VALUE - now) / 1000) * 1000
                    else value?.let { runCatching {
                        java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US).apply { isLenient = false }.parse(it)?.time
                    }.getOrNull() } ?: (now + 60_000)
                cooldowns[request.url.host] = retryAt
                throw IOException("DramaLive service rate limited; try again later")
            }
            if (!response.isSuccessful) throw IOException("DramaLive $path: HTTP ${response.code}")
            val root = try { JSONObject(decrypt(response.body?.string().orEmpty())) }
                catch (e: Exception) { throw IOException("Invalid DramaLive $path response", e) }
            if (root.optInt("result", -1) !in 0..1) throw IOException(
                root.optJSONObject("message")?.optString("en")?.takeIf { it.isNotBlank() } ?: "DramaLive $path failed")
            root
        }
    }

    fun channels(): List<Channel> {
        synchronized(catalogLock) {
            if (catalog.isNotEmpty() && System.currentTimeMillis() - catalogAt < 120_000) return catalog
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            val topics = objects(api("getliveTopics", mapOf("type" to "tv")).opt("live_topics"))
                .filter { it.optString("id_topic").isNotBlank() }.distinctBy { it.optString("id_topic") }
                .take(12)
            val pool = Executors.newFixedThreadPool(3)
            val pages = try {
                val jobs = topics.map { topic -> pool.submit(Callable {
                    val rows = objects(api("getLiveByTopic", mapOf("type" to "tv", "topic" to topic.getString("id_topic"))).opt("live"))
                    rows.mapNotNull { row ->
                        val ref = row.optString("id_live").takeIf { it.matches(REF) } ?: return@mapNotNull null
                        val name = row.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        Channel("channel:$ref", name.take(160), topic.optString("name_topic").take(120),
                            row.optString("img_url").takeIf { it.toHttpUrlOrNull() != null })
                    }
                }) }
                jobs.map { job -> try {
                    job.get((deadline - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS)
                } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw java.io.InterruptedIOException() }
                    catch (_: Exception) { job.cancel(true); emptyList() } }
            } finally { pool.shutdownNow() }
            // The v2 host displays at most 2,000 channels. Interleave groups so one large country list cannot hide every other group.
            val result = linkedMapOf<String, Channel>()
            var index = 0
            while (result.size < 2000 && pages.any { it.size > index }) {
                for (page in pages) {
                    page.getOrNull(index)?.let { result.putIfAbsent(it.ref, it) }
                    if (result.size == 2000) break
                }
                index++
            }
            if (result.isEmpty() && topics.isNotEmpty()) throw IOException("DramaLive channel catalog unavailable")
            return result.values.toList().also { catalog = it; catalogAt = System.currentTimeMillis() }
        }
    }

    fun resolve(ref: String): List<Stream> {
        val channel = ref.removePrefix("channel:")
        if (!ref.startsWith("channel:") || !channel.matches(REF)) return emptyList()
        val descriptors = objects(api("getLiveAllStreamsById", mapOf("id" to channel)).opt("live")).flatMap { row ->
            listOf(Descriptor(row.optString("url"), row.optString("agent"), "Server 1")) +
                row.optString("backup").split(" -;- ").mapIndexedNotNull { i, entry ->
                    val parts = entry.trim().split(" -- ", limit = 2)
                    if (parts.size != 2 || parts[0].isBlank()) null else Descriptor(parts[0], parts[1], "Server ${i + 2}")
                }
        }.distinctBy { it.url to it.agent }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        val pool = Executors.newFixedThreadPool(4)
        return try {
            descriptors.map { item -> pool.submit(Callable { resolve(channel, item, emptySet()) }) }
                .flatMap { future -> try { future.get((deadline - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS) }
                    catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw java.io.InterruptedIOException() }
                    catch (_: Exception) { future.cancel(true); emptyList() } }
                .distinctBy { it.url to it.headers }
        } finally { pool.shutdownNow() }
    }

    private data class Descriptor(val url: String, val agent: String, val quality: String)
    private fun resolve(id: String, item: Descriptor, visited: Set<Pair<String, String>>): List<Stream> {
        val identity = item.url to item.agent
        if (item.url.isBlank() || item.url == "1" || identity in visited || visited.size >= 6) return emptyList()
        if (item.agent.equals("redirect", true) || item.url.contains(".LS.V2", true)) {
            val root = api("getLiveByRedirect", mapOf("id" to id, "url" to item.url, "agent" to item.agent), true)
            return objects(root.opt("data")).flatMap { data ->
                resolve(id, Descriptor(data.optString("url"), data.optString("agent"), data.optString("name", item.quality)), visited + identity)
            }
        }
        return listOfNotNull(stream(item))
    }

    private fun stream(item: Descriptor): Stream? {
        val advanced = if (item.url.trimStart().startsWith('{')) runCatching { JSONObject(item.url) }.getOrNull() ?: return null else null
        val url = (advanced?.optString("url") ?: item.url).toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || advanced?.has("drm") == true) return null
        val agent = advanced?.optString("agent")?.takeIf { it.isNotBlank() } ?: item.agent
        val headers = linkedMapOf("User-Agent" to (agent.takeIf { it !in setOf("", "advanced", "hls", "dash") } ?: UA))
        advanced?.optJSONObject("headers")?.let { values -> values.keys().forEach { name ->
            if (name.lowercase() !in setOf("host", "connection", "content-length", "transfer-encoding", "range")) {
                val value = values.getString(name)
                if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
                headers.keys.firstOrNull { it.equals(name, true) }?.let(headers::remove)
                headers[name] = value
            }
        } }
        val type = advanced?.optString("mediatype")?.takeIf { it.isNotBlank() } ?: item.agent
        val format = when {
            type.equals("hls", true) || url.encodedPath.endsWith(".m3u8", true) -> Format.HLS
            type.equals("dash", true) || url.encodedPath.endsWith(".mpd", true) -> Format.DASH
            url.encodedPath.endsWith(".mp4", true) -> Format.MP4
            else -> Format.AUTO
        }
        val swaps = advanced?.optJSONObject("swap")
        if (format == Format.AUTO && (url.host == "youtu.be" || url.host == "youtube.com" ||
                url.host.endsWith(".youtube.com") || url.encodedPath.endsWith(".html", true) ||
                url.encodedPath.endsWith(".htm", true))) return null
        if (swaps != null && swaps.length() > 0 && format != Format.HLS) return null
        val streamUrl = if (swaps != null && swaps.length() > 0) DramaLiveRelay.register(url, headers, swaps, http) else url.toString()
        return Stream(streamUrl, format, advanced?.optString("description")?.takeIf { it.isNotBlank() } ?: item.quality,
            headers = if (streamUrl == url.toString()) headers else emptyMap())
    }

    companion object {
        const val LIVE = "http://live.counterstrikereplay.shop/api/live/livedrama/v13.0.0/"
        const val REDIRECT = "http://redirect.counterstrikereplay.shop/redirect/"
        const val MAIN = "http://main.syncmailserviceprovider.work/api/live/livedrama/v13.0.0/"
        private val REF = Regex("[A-Za-z0-9_-]{1,160}")
        private const val UA = "Dalvik/2.1.0 (Linux; U; Android 12; sdk_gphone64_x86_64 Build/SE1A.220826.008)"
        private val KEY = SecretKeySpec("0123456789abcdef".toByteArray(), "AES")
        private val IV = "fedcba9876543210".toByteArray()
        internal fun encrypt(text: String): String {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.ENCRYPT_MODE, KEY, IvParameterSpec(IV))
            return Base64Compat.encode(c.doFinal(text.toByteArray(Charsets.UTF_8))) + "\n:" + Base64Compat.encode(IV)
        }
        internal fun decrypt(text: String): String {
            val parts = text.trim().split(':', limit = 2)
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, KEY, IvParameterSpec(if (parts.size == 2) Base64Compat.decode(parts[1]) else IV))
            return String(c.doFinal(Base64Compat.decode(parts[0])), Charsets.UTF_8)
        }
        private fun objects(value: Any?): List<JSONObject> = when (value) {
            is JSONObject -> listOf(value)
            is JSONArray -> (0 until value.length()).mapNotNull(value::optJSONObject)
            is String -> if (value.trimStart().firstOrNull() in listOf('{', '[')) runCatching {
                objects(org.json.JSONTokener(value).nextValue()) }.getOrDefault(emptyList()) else emptyList()
            else -> emptyList()
        }
    }
}
